package com.asbg.awsstudymcp.message;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.session.SessionIds;
import com.asbg.awsstudymcp.session.SessionItem;
import com.asbg.awsstudymcp.session.SessionRepository;

// 대화(MESSAGE) 저장·조회. REST 엔드포인트는 없고 질문 API와 기록 저장이 호출한다.
// userId는 CurrentUserProvider에서 얻은 값만 넘긴다. 세션이 없거나 다른 사용자의 것이면 SESSION_001
@Service
public class MessageService {

	static final int MAX_QUESTION_LENGTH = 2_000;
	static final int MAX_ANSWER_LENGTH = 20_000;
	static final int RECENT_COUNT = 5;
	static final int AUTO_TITLE_LENGTH = 30;
	static final int MAX_SAVE_ATTEMPTS = 10;

	private final SessionRepository sessions;
	private final MessageRepository messages;
	private final Clock clock;

	@Autowired
	public MessageService(SessionRepository sessions, MessageRepository messages) {
		this(sessions, messages, Clock.systemUTC());
	}

	MessageService(SessionRepository sessions, MessageRepository messages, Clock clock) {
		this.sessions = sessions;
		this.messages = messages;
		this.clock = clock;
	}

	// AI 대화 문맥용. 최근 5개까지를 오래된 순으로 돌려준다.
	public List<MessageItem> findRecent(String userId, String sessionId) {
		requireSession(userId, sessionId);
		return messages.findNewest(userId, sessionId, null, RECENT_COUNT).reversed();
	}

	// "기록으로 저장"용. 마지막 기록 이후의 메시지를 오래된 순으로 전부 돌려준다.
	public Unrecorded findUnrecorded(String userId, String sessionId) {
		String lastRecorded = requireSession(userId, sessionId).getLastRecordedMessageId();
		return new Unrecorded(lastRecorded, messages.findAllAfter(userId, sessionId, lastRecorded));
	}

	// 답변이 정상 완료된 턴 하나를 저장하고 세션의 updatedAt(첫 메시지면 제목도)을 함께 바꾼다.
	// referenceQaIds는 실제 AI 입력 문맥에 넣은 QA만 넘긴다. 삭제·WRONG QA 제외는 호출자 책임이다.
	// 반환하는 createdAt은 논리적 시각이다. 세션의 updatedAt이 현재 시각 이후면 updatedAt + 1ms라서 미래 시각일 수 있다.
	public MessageItem save(String userId, String sessionId, String question, String answer,
			List<String> referenceQaIds) {
		return save(userId, sessionId, question, answer, referenceQaIds, null);
	}

	public void requirePendingAnswer(String userId, String sessionId, String requestId) {
		if (messages.hasAnswerOutcome(userId, sessionId, requestId)) {
			throw new ApiException(CommonErrorCode.CONFLICT, "이미 중지됐거나 저장된 답변 요청입니다.");
		}
	}

	public void cancelAnswer(String userId, String sessionId, String requestId) {
		requireSession(userId, sessionId);
		if (!messages.cancelAnswer(userId, sessionId, requestId)) {
			throw new ApiException(CommonErrorCode.CONFLICT, "이미 저장된 답변입니다.");
		}
	}

	public MessageItem save(String userId, String sessionId, String question, String answer,
			List<String> referenceQaIds, String requestId) {
		SessionIds.require(sessionId);
		String q = requireText(question, "question", MAX_QUESTION_LENGTH);
		String a = requireText(answer, "answer", MAX_ANSWER_LENGTH);
		List<String> references = distinct(referenceQaIds);

		for (int attempt = 0; attempt < MAX_SAVE_ATTEMPTS; attempt++) {
			if (attempt > 0) {
				backOff(attempt);
			}
			// 세션을 먼저 읽어야 한다. 그 뒤에 끼어든 저장은 updatedAt 조건에서 걸린다.
			SessionItem session = requireSession(userId, sessionId);
			List<MessageItem> last = messages.findNewest(userId, sessionId, null, 1);

			Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
			Instant updatedAt = now.isAfter(session.getUpdatedAt()) ? now : session.getUpdatedAt().plusMillis(1);
			String messageId = Ulid.after(last.isEmpty() ? null : last.getFirst().getMessageId(), now);

			MessageItem message = MessageItem.create(userId, sessionId, messageId, updatedAt);
			message.setQuestion(q);
			message.setAnswer(a);
			message.setReferenceQaIds(references);
			message.setReferenceCount(references.size());

			boolean autoTitle = last.isEmpty() && SessionItem.DEFAULT_TITLE.equals(session.getTitle());
			String title = autoTitle ? titleFrom(q) : null;
			boolean saved = requestId == null ? messages.save(message, session, updatedAt, title)
					: messages.save(message, session, updatedAt, title, requestId);
			if (saved) {
				return message;
			}
		}
		throw new ApiException(CommonErrorCode.CONFLICT, "다른 요청이 같은 세션에 저장하고 있습니다. 다시 시도해 주세요.");
	}

	private SessionItem requireSession(String userId, String sessionId) {
		SessionIds.require(sessionId);
		return sessions.find(userId, sessionId).orElseThrow(SessionIds::notFound);
	}

	// 질문 앞 30자(코드 포인트 기준). 줄바꿈은 공백으로 바꾼다.
	// 정리한 결과가 비면(예: 질문이 U+0085 하나뿐) null을 돌려줘 기본 제목을 유지한다.
	private static String titleFrom(String question) {
		String line = question.replaceAll("\\R", " ").strip();
		if (line.isEmpty()) {
			return null;
		}
		if (line.codePointCount(0, line.length()) <= AUTO_TITLE_LENGTH) {
			return line;
		}
		return line.substring(0, line.offsetByCodePoints(0, AUTO_TITLE_LENGTH)).strip();
	}

	private static List<String> distinct(List<String> referenceQaIds) {
		if (referenceQaIds == null) {
			return new ArrayList<>();
		}
		if (referenceQaIds.stream().anyMatch(id -> id == null || id.isBlank())) {
			throw new ApiException(CommonErrorCode.VALIDATION_FAILED, "referenceQaIds에 빈 값이 있습니다.");
		}
		return new ArrayList<>(new LinkedHashSet<>(referenceQaIds));
	}

	private static String requireText(String value, String field, int maxLength) {
		if (value == null || value.isBlank()) {
			throw new ApiException(CommonErrorCode.VALIDATION_FAILED, field + "은(는) 비어 있을 수 없습니다.");
		}
		String stripped = value.strip();
		if (stripped.length() > maxLength) {
			throw new ApiException(CommonErrorCode.VALIDATION_FAILED, field + "은(는) " + maxLength + "자 이하여야 합니다.");
		}
		return stripped;
	}

	// 동시에 밀린 요청이 한꺼번에 다시 부딪히지 않게 잠깐 쉰다.
	private static void backOff(int attempt) {
		try {
			Thread.sleep(ThreadLocalRandom.current().nextLong(1, 5L * attempt + 1));
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("MESSAGE 저장이 중단되었습니다.", e);
		}
	}

	// lastRecordedMessageId는 아직 기록한 적이 없으면 null
	public record Unrecorded(String lastRecordedMessageId, List<MessageItem> messages) {
	}

}
