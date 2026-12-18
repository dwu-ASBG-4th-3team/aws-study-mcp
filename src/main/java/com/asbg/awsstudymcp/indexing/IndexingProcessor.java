package com.asbg.awsstudymcp.indexing;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.search.IndexingEvent;
import com.asbg.awsstudymcp.search.embedding.EmbeddingException;
import com.asbg.awsstudymcp.search.embedding.EmbeddingProvider;

/**
 * 인덱싱 메시지 하나를 처리한다 (docs/indexing.md 3~6절, docs/erd-spec.md 4.3).
 * 메시지 내용이 아니라 처리 시점의 DynamoDB 최신 상태에 벡터를 맞추므로 중복·순서 역전에도 결과가 같다.
 *
 * <p>성공하면 그냥 돌아오고, SQS가 다시 전달해야 하면 {@link IndexingException}을 던진다.
 */
class IndexingProcessor {

	private static final Logger log = LoggerFactory.getLogger(IndexingProcessor.class);

	/** 처리 중 QA가 수정·평가돼 version이 바뀌면 같은 실행 안에서 다시 처리하는 횟수 */
	static final int MAX_VERSION_RETRIES = 3;
	/** 이 수신 횟수에서도 재시도 가능 오류가 나면 FAILED를 기록한다 (큐 maxReceiveCount와 같음) */
	static final int MAX_RECEIVE_COUNT = 3;

	private final QaIndexStore store;
	private final VectorStore vectors;
	private final EmbeddingProvider embedding;
	private final Clock clock;

	IndexingProcessor(QaIndexStore store, VectorStore vectors, EmbeddingProvider embedding, Clock clock) {
		this.store = store;
		this.vectors = vectors;
		this.embedding = embedding;
		this.clock = clock;
	}

	/**
	 * @param receiveCount SQS ApproximateReceiveCount (처음 받으면 1)
	 */
	void process(IndexingEvent event, int receiveCount) {
		if (event.op() == IndexingEvent.Op.DELETE) {
			delete(event);
			return;
		}
		try {
			index(event);
		}
		catch (EmbeddingException e) {
			if (!e.isRetryable()) {
				// 다시 해도 같은 결과(잘못된 키·입력, 차원 불일치)라서 FAILED만 남기고 메시지는 성공 처리한다.
				fail(event, "EMBEDDING_REJECTED");
				return;
			}
			throw retryOrFail(event, receiveCount, e.isRateLimited() ? "EMBEDDING_RATE_LIMITED"
					: "EMBEDDING_UNAVAILABLE", e);
		}
		catch (IndexingException e) {
			throw e;
		}
		catch (RuntimeException e) {
			// DynamoDB·S3 Vectors 오류. 권한·설정 오류도 고친 뒤 DLQ 재드라이브할 수 있도록 다시 전달한다.
			throw retryOrFail(event, receiveCount, "AWS_ERROR", e);
		}
	}

	private void delete(IndexingEvent event) {
		// 삭제 이벤트가 잘못 왔거나 같은 qaId가 다시 생긴 경우에는 지우지 않는다.
		if (store.find(event.userId(), event.qaId()).isEmpty()) {
			vectors.delete(event.qaId());
		}
	}

	private void index(IndexingEvent event) {
		// 같은 질문이면 다시 처리할 때 임베딩을 재사용해 Lambda 제한시간 안에 끝낸다.
		Map<String, List<Float>> embedded = new HashMap<>();
		for (int attempt = 1; attempt <= MAX_VERSION_RETRIES; attempt++) {
			Optional<QaSnapshot> found = store.find(event.userId(), event.qaId());
			if (found.isEmpty()) {
				vectors.delete(event.qaId());
				return;
			}
			QaSnapshot qa = found.get();
			if (qa.isIndexed(embedding.modelId())) {
				return;
			}
			if (!store.markProcessing(qa, embedding.modelId())) {
				continue;
			}
			List<Float> vector = vectorFor(event.op(), qa, embedded);
			vectors.put(qa.qaId(), vector, qa);

			Optional<QaSnapshot> after = store.find(event.userId(), event.qaId());
			if (after.isEmpty()) {
				// 처리 중 삭제됐으면 방금 저장한 벡터를 지운다.
				vectors.delete(event.qaId());
				return;
			}
			if (after.get().version() == qa.version()
					&& store.markCompleted(qa, embedding.modelId(), Instant.now(clock))) {
				return;
			}
			// version이 바뀌었으면 최신 내용으로 같은 qaId 벡터를 다시 쓴다.
			// 지연된 이전 버전 작업이 최신 벡터를 덮어쓴 경우도 여기서 복구된다.
			log.atInfo().addKeyValue("qaId", qa.qaId()).addKeyValue("attempt", attempt).log("인덱싱 중 QA 변경, 다시 처리");
		}
		throw new IndexingException("version 충돌이 " + MAX_VERSION_RETRIES + "번 이어짐");
	}

	private List<Float> vectorFor(IndexingEvent.Op op, QaSnapshot qa, Map<String, List<Float>> embedded) {
		List<Float> cached = embedded.get(qa.question());
		if (cached != null) {
			return cached;
		}
		// 메타데이터만 바뀐 경우 현재 모델로 만든 벡터가 있으면 값은 그대로 쓴다.
		if (op == IndexingEvent.Op.UPDATE_META && embedding.modelId().equals(qa.embeddingModel())) {
			Optional<List<Float>> existing = vectors.find(qa.qaId());
			if (existing.isPresent()) {
				embedded.put(qa.question(), existing.get());
				return existing.get();
			}
		}
		List<Float> vector = embedding.embedDocument(title(qa.domain()), qa.question());
		embedded.put(qa.question(), vector);
		return vector;
	}

	private IndexingException retryOrFail(IndexingEvent event, int receiveCount, String errorCode,
			RuntimeException cause) {
		if (receiveCount >= MAX_RECEIVE_COUNT) {
			fail(event, errorCode);
		}
		return new IndexingException("인덱싱 실패: " + errorCode, cause);
	}

	// 최신 상태를 다시 읽어 원인을 구분한다. 없으면 벡터 삭제, 같은 버전·모델로 끝났으면 그대로 둔다.
	private void fail(IndexingEvent event, String errorCode) {
		try {
			Optional<QaSnapshot> found = store.find(event.userId(), event.qaId());
			if (found.isEmpty()) {
				vectors.delete(event.qaId());
				return;
			}
			QaSnapshot qa = found.get();
			if (qa.isIndexed(embedding.modelId())) {
				return;
			}
			if (!store.markFailed(qa, embedding.modelId(), errorCode)) {
				log.atWarn().addKeyValue("qaId", qa.qaId()).log("FAILED 기록 조건 실패, 재처리에 맡김");
			}
		}
		catch (RuntimeException e) {
			log.atWarn().addKeyValue("qaId", event.qaId()).setCause(e).log("FAILED 기록 실패");
		}
	}

	/** 임베딩 제목. docs/indexing.md 3절의 도메인 영어 이름 */
	static String title(Domain domain) {
		if (domain == null) {
			return null;
		}
		return switch (domain) {
			case CONCEPTS -> "Cloud Concepts";
			case SECURITY -> "Security and Compliance";
			case TECH -> "Cloud Technology and Services";
			case BILLING -> "Billing, Pricing, and Support";
			case UNCLASSIFIED -> null;
		};
	}

}
