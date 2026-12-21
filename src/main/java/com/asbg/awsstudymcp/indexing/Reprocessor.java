package com.asbg.awsstudymcp.indexing;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.asbg.awsstudymcp.qa.enums.EmbeddingStatus;
import com.asbg.awsstudymcp.search.IndexingEvent;
import com.asbg.awsstudymcp.search.IndexingEvent.Op;

/**
 * 인덱싱이 끝나지 않았거나 벡터와 맞지 않는 QA를 찾아 이벤트를 다시 발행한다 (docs/indexing.md 6-3, 7-3).
 * <ul>
 * <li>{@link #republish()}: 30분마다. 발행 누락·실패·모델 불일치·메타데이터 반영 누락</li>
 * <li>{@link #verifyVectors()}: 하루 1회. QA 없는 벡터 삭제, 벡터 qaVersion과 indexedVersion 불일치 재처리</li>
 * </ul>
 * G0에서 인덱싱 없이 저장된 QA는 PENDING이라 첫 {@link #republish()}가 백필한다.
 */
class Reprocessor {

	private static final Logger log = LoggerFactory.getLogger(Reprocessor.class);

	/** 저장·평가 직후의 정상 처리와 겹치지 않도록 이 시간이 지난 QA만 다시 발행한다. */
	static final Duration SETTLE_TIME = Duration.ofMinutes(10);
	/** QA마다 자동으로 다시 발행하는 최대 횟수. 넘으면 알람 대상으로 둔다. */
	static final int MAX_ATTEMPTS = 5;
	/** 한 번 실행에서 발행하는 최대 개수 (Lambda 제한시간 보호). 남은 것은 다음 실행이 이어서 한다. */
	static final int MAX_PER_RUN = 500;

	enum Reason {

		/** PENDING·PROCESSING으로 남음 (발행 실패, Lambda 중단, G0 데이터) */
		NOT_INDEXED(Op.UPSERT),
		/** FAILED */
		FAILED(Op.UPSERT),
		/** 다른 모델로 인덱싱됨 (모델 전환 백필에서 빠짐) */
		MODEL_MISMATCH(Op.UPSERT),
		/** COMPLETED지만 평가 등으로 version이 올라감 (UPDATE_META 발행 실패) */
		STALE_METADATA(Op.UPDATE_META);

		final Op op;

		Reason(Op op) {
			this.op = op;
		}

	}

	record Summary(Map<Reason, Integer> published, int exhausted, int skipped) {
	}

	record VerifySummary(int vectors, int orphansDeleted, int versionMismatches, int unknownOwner) {
	}

	private final QaIndexStore store;
	private final VectorStore vectors;
	private final IndexingQueue queue;
	private final String currentModel;
	private final Clock clock;

	Reprocessor(QaIndexStore store, VectorStore vectors, IndexingQueue queue, String currentModel, Clock clock) {
		this.store = store;
		this.vectors = vectors;
		this.queue = queue;
		this.currentModel = currentModel;
		this.clock = clock;
	}

	Summary republish() {
		Instant now = Instant.now(clock);
		Map<Reason, Integer> published = new EnumMap<>(Reason.class);
		int[] exhausted = { 0 };
		int[] skipped = { 0 };
		store.scanQa(qa -> {
			Reason reason = reason(qa, now);
			if (reason == null) {
				return;
			}
			if (qa.embeddingAttempts() >= MAX_ATTEMPTS) {
				exhausted[0]++;
				// 자동 재처리를 멈춘 QA. CloudWatch 지표 필터로 알람을 건다.
				log.atWarn().addKeyValue("qaId", qa.qaId()).addKeyValue("reason", reason).log("자동 재처리 중단");
				return;
			}
			if (published.values().stream().mapToInt(Integer::intValue).sum() >= MAX_PER_RUN) {
				skipped[0]++;
				return;
			}
			if (send(qa, reason.op, now)) {
				published.merge(reason, 1, Integer::sum);
			}
		});
		Summary summary = new Summary(published, exhausted[0], skipped[0]);
		log.atInfo().addKeyValue("published", published).addKeyValue("exhausted", exhausted[0])
			.addKeyValue("skipped", skipped[0]).log("재처리 발행 완료");
		return summary;
	}

	Reason reason(QaSnapshot qa, Instant now) {
		boolean settled = qa.updatedAt() == null || !qa.updatedAt().isAfter(now.minus(SETTLE_TIME));
		EmbeddingStatus status = qa.embeddingStatus();
		if (status == EmbeddingStatus.FAILED) {
			return Reason.FAILED;
		}
		if (status != EmbeddingStatus.COMPLETED) {
			return settled ? Reason.NOT_INDEXED : null;
		}
		if (!currentModel.equals(qa.embeddingModel())) {
			return Reason.MODEL_MISMATCH;
		}
		if (qa.indexedVersion() == null || qa.indexedVersion() != qa.version()) {
			return settled ? Reason.STALE_METADATA : null;
		}
		return null;
	}

	VerifySummary verifyVectors() {
		Instant now = Instant.now(clock);
		List<VectorStore.VectorInfo> all = new ArrayList<>();
		vectors.forEach(all::add);
		List<Map.Entry<String, String>> keys = new ArrayList<>();
		int unknownOwner = 0;
		for (VectorStore.VectorInfo vector : all) {
			if (vector.userId() == null) {
				// 소유자를 모르면 DynamoDB 키를 만들 수 없다. 메타데이터를 다시 쓰도록 남겨 둔다.
				unknownOwner++;
				log.atWarn().addKeyValue("qaId", vector.qaId()).log("userId 없는 벡터");
				continue;
			}
			keys.add(Map.entry(vector.userId(), vector.qaId()));
		}
		Map<String, QaSnapshot> qas = store.findAll(keys);
		int orphans = 0;
		int mismatches = 0;
		for (VectorStore.VectorInfo vector : all) {
			if (vector.userId() == null) {
				continue;
			}
			QaSnapshot qa = qas.get(vector.qaId());
			if (qa == null || !vector.userId().equals(qa.userId())) {
				// 삭제 이벤트 발행 실패 등으로 남은 벡터
				vectors.delete(vector.qaId());
				orphans++;
				continue;
			}
			// 완료 표시는 있지만 벡터가 다른 버전: 벡터 저장 뒤 Lambda가 중단된 경우.
			// 끝나지 않은 QA는 republish()가 맡는다.
			boolean settled = qa.updatedAt() == null || !qa.updatedAt().isAfter(now.minus(SETTLE_TIME));
			if (qa.isIndexed(currentModel) && settled && !qa.indexedVersion().equals(vector.qaVersion())
					&& store.markPending(qa) && send(qa, Op.UPSERT, now)) {
				mismatches++;
			}
		}
		VerifySummary summary = new VerifySummary(all.size(), orphans, mismatches, unknownOwner);
		log.atInfo().addKeyValue("summary", summary).log("벡터 정합성 점검 완료");
		return summary;
	}

	// 횟수를 먼저 올려 상한을 지킨다. 발행이 실패하면 그 횟수는 쓴 것으로 치고 다음 실행에 맡긴다.
	private boolean send(QaSnapshot qa, Op op, Instant now) {
		if (!store.claimRetry(qa, currentModel, MAX_ATTEMPTS)) {
			return false;
		}
		try {
			queue.send(IndexingEvent.of(op, qa.userId(), qa.qaId(), now));
			return true;
		}
		catch (RuntimeException e) {
			log.atWarn().addKeyValue("qaId", qa.qaId()).setCause(e).log("재처리 발행 실패");
			return false;
		}
	}

}
