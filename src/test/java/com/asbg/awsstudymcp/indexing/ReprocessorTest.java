package com.asbg.awsstudymcp.indexing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.asbg.awsstudymcp.common.Keys;
import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.qa.QaItem;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.EmbeddingStatus;
import com.asbg.awsstudymcp.qa.enums.Source;
import com.asbg.awsstudymcp.qa.enums.Verification;
import com.asbg.awsstudymcp.search.IndexingEvent;
import com.asbg.awsstudymcp.search.IndexingEvent.Op;
import com.asbg.awsstudymcp.search.embedding.EmbeddingProvider;
import com.asbg.awsstudymcp.support.LocalDynamoDb;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient;
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.enhanced.dynamodb.TableSchema;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import tools.jackson.databind.json.JsonMapper;

class ReprocessorTest {

	private static final String MODEL = "gemini-embedding-2";
	private static final Instant NOW = Instant.parse("2026-12-18T03:00:00Z");
	private static final Instant OLD = NOW.minus(Duration.ofHours(1));
	private static final Instant FRESH = NOW.minus(Duration.ofMinutes(1));

	private static DynamoDbClient client;
	private static DynamoDbEnhancedClient enhanced;

	private final String user = Ulid.next();
	private final FakeVectorStore vectors = new FakeVectorStore();
	private final List<IndexingEvent> sent = new ArrayList<>();
	private DynamoDbTable<QaItem> table;
	private QaIndexStore store;
	private Reprocessor reprocessor;
	private RuntimeException sendFailure;

	@BeforeAll
	static void startDynamoDb() {
		client = LocalDynamoDb.client();
		enhanced = DynamoDbEnhancedClient.builder().dynamoDbClient(client).build();
	}

	@BeforeEach
	void setup() {
		// scan 결과가 다른 테스트와 섞이지 않게 테스트마다 테이블을 만든다.
		table = enhanced.table("reprocess-" + Ulid.next(), TableSchema.fromBean(QaItem.class));
		LocalDynamoDb.createTable(table);
		store = new QaIndexStore(client, table.tableName());
		reprocessor = new Reprocessor(store, vectors, event -> {
			if (sendFailure != null) {
				throw sendFailure;
			}
			sent.add(event);
		}, MODEL, Clock.fixed(NOW, ZoneOffset.UTC));
	}

	@Test
	void 대상별로_다시_발행하고_횟수를_올린다() {
		String pendingOld = put(OLD, Map.of());
		put(FRESH, Map.of());
		String processingOld = put(OLD, Map.of("embeddingStatus", s("PROCESSING")));
		String failedFresh = put(FRESH, Map.of("embeddingStatus", s("FAILED")));
		put(OLD, completed(1, MODEL));
		String otherModel = put(FRESH, completed(1, "gemini-embedding-1"));
		String staleMeta = put(OLD, completedThenRated());
		put(FRESH, completedThenRated());

		Reprocessor.Summary summary = reprocessor.republish();

		assertThat(sent).extracting(IndexingEvent::qaId, IndexingEvent::op)
			.containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple(pendingOld, Op.UPSERT),
					org.assertj.core.groups.Tuple.tuple(processingOld, Op.UPSERT),
					org.assertj.core.groups.Tuple.tuple(failedFresh, Op.UPSERT),
					org.assertj.core.groups.Tuple.tuple(otherModel, Op.UPSERT),
					org.assertj.core.groups.Tuple.tuple(staleMeta, Op.UPDATE_META));
		assertThat(summary.published()).containsEntry(Reprocessor.Reason.NOT_INDEXED, 2)
			.containsEntry(Reprocessor.Reason.FAILED, 1)
			.containsEntry(Reprocessor.Reason.MODEL_MISMATCH, 1)
			.containsEntry(Reprocessor.Reason.STALE_METADATA, 1);
		assertThat(sent).allSatisfy(e -> assertThat(e.userId()).isEqualTo(user));
		assertThat(snapshot(pendingOld).embeddingAttempts()).isEqualTo(1);
	}

	@Test
	void 다섯_번_발행한_뒤에는_멈춘다() {
		String failed = put(OLD, Map.of("embeddingStatus", s("FAILED")));

		for (int i = 0; i < 7; i++) {
			reprocessor.republish();
		}

		assertThat(sent).hasSize(Reprocessor.MAX_ATTEMPTS);
		assertThat(snapshot(failed).embeddingAttempts()).isEqualTo(Reprocessor.MAX_ATTEMPTS);
		assertThat(reprocessor.republish().exhausted()).isEqualTo(1);
	}

	@Test
	void 발행에_실패하면_세지_않는다() {
		put(OLD, Map.of());
		sendFailure = new RuntimeException("sqs down");

		assertThat(reprocessor.republish().published()).isEmpty();
	}

	@Test
	void 인덱싱이_끝나면_재처리_횟수를_지운다() {
		String qaId = put(OLD, Map.of("embeddingStatus", s("FAILED")));
		reprocessor.republish();
		processor().process(IndexingEvent.of(Op.UPSERT, user, qaId, NOW), 1);

		QaSnapshot qa = snapshot(qaId);
		assertThat(qa.embeddingStatus()).isEqualTo(EmbeddingStatus.COMPLETED);
		assertThat(qa.embeddingAttempts()).isZero();
	}

	@Test
	void 읽은_뒤_인덱싱이_끝난_QA는_재처리_횟수를_올리지_않는다() {
		String qaId = put(OLD, Map.of("embeddingStatus", s("PROCESSING")));
		QaSnapshot read = snapshot(qaId);
		// 재처리가 PROCESSING으로 읽은 사이 인덱싱이 끝난다 (version은 그대로).
		processor().process(IndexingEvent.of(Op.UPSERT, user, qaId, NOW), 1);

		assertThat(store.claimRetry(read, MODEL, Reprocessor.MAX_ATTEMPTS)).isFalse();
		assertThat(snapshot(qaId).embeddingAttempts()).isZero();
		// 모델이 바뀌면 같은 항목도 다시 재처리 대상이다.
		assertThat(store.claimRetry(read, "gemini-embedding-3", Reprocessor.MAX_ATTEMPTS)).isTrue();
	}

	@Test
	void 정합성_점검은_QA_없는_벡터를_지우고_버전이_다른_벡터를_다시_처리한다() {
		String ok = put(OLD, Map.of());
		String stale = put(OLD, Map.of());
		IndexingProcessor processor = processor();
		processor.process(IndexingEvent.of(Op.UPSERT, user, ok, NOW), 1);
		processor.process(IndexingEvent.of(Op.UPSERT, user, stale, NOW), 1);
		// stale: 벡터는 v1인데 QA는 v2로 완료 표시 (벡터 저장 뒤 Lambda가 중단된 경우)
		update(stale, Map.of("version", n(2), "indexedVersion", n(2)));
		String orphan = Ulid.next();
		vectors.stored.put(orphan, List.of(1f));
		vectors.metadata.put(orphan, snapshotOf(orphan, 1));
		String ownerless = Ulid.next();
		vectors.stored.put(ownerless, List.of(1f));

		Reprocessor.VerifySummary summary = reprocessor.verifyVectors();

		assertThat(summary).isEqualTo(new Reprocessor.VerifySummary(4, 1, 1, 1));
		assertThat(vectors.stored).containsOnlyKeys(ok, stale, ownerless);
		assertThat(sent).extracting(IndexingEvent::qaId).containsExactly(stale);
		assertThat(snapshot(stale).embeddingStatus()).isEqualTo(EmbeddingStatus.PENDING);

		processor.process(sent.get(0), 1);

		assertThat(vectors.metadata.get(stale).version()).isEqualTo(2L);
		assertThat(snapshot(stale).embeddingStatus()).isEqualTo(EmbeddingStatus.COMPLETED);
	}

	@Test
	void 핸들러는_mode로_작업을_고른다() {
		Reprocessor mocked = mock(Reprocessor.class);
		when(mocked.republish()).thenReturn(new Reprocessor.Summary(Map.of(), 0, 0));
		when(mocked.verifyVectors()).thenReturn(new Reprocessor.VerifySummary(0, 0, 0, 0));
		ReprocessHandler handler = new ReprocessHandler(mocked);

		handler.handleRequest(null, null);
		handler.handleRequest(Map.of("mode", "VERIFY_VECTORS"), null);

		verify(mocked).republish();
		verify(mocked).verifyVectors();
		assertThatThrownBy(() -> handler.handleRequest(Map.of("mode", "X"), null))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 다시_발행한_메시지는_인덱싱_Lambda가_읽는_형식이다() {
		JsonMapper mapper = JsonMapper.builder().build();
		IndexingEvent event = IndexingEvent.of(Op.UPDATE_META, user, "qa1", Instant.parse("2026-12-18T03:00:00Z"));

		String json = SqsIndexingQueue.toJson(mapper, event);

		assertThat(json).contains("\"requestedAt\":\"2026-12-18T03:00:00.000Z\"");
		assertThat(new IndexingHandler(null, mapper).parse(json)).isEqualTo(event);
	}

	private IndexingProcessor processor() {
		return new IndexingProcessor(store, vectors, new FixedEmbedding(), Clock.fixed(NOW, ZoneOffset.UTC));
	}

	private String put(Instant updatedAt, Map<String, AttributeValue> attributes) {
		String qaId = Ulid.next();
		QaItem item = QaItem.create(user, qaId, Domain.TECH, updatedAt);
		item.setQuestion("q");
		item.setAnswer("a");
		item.setSource(Source.USER);
		item.setVerification(Verification.UNVERIFIED);
		table.putItem(item);
		if (!attributes.isEmpty()) {
			update(qaId, attributes);
		}
		return qaId;
	}

	private static Map<String, AttributeValue> completed(long indexedVersion, String model) {
		return Map.of("embeddingStatus", s("COMPLETED"), "indexedVersion", n(indexedVersion), "embeddingModel",
				s(model));
	}

	// 완료 뒤 평가로 version만 오른 상태
	private static Map<String, AttributeValue> completedThenRated() {
		Map<String, AttributeValue> values = new HashMap<>(completed(1, MODEL));
		values.put("version", n(2));
		return values;
	}

	private void update(String qaId, Map<String, AttributeValue> attributes) {
		Map<String, String> names = new HashMap<>();
		Map<String, AttributeValue> values = new HashMap<>();
		List<String> sets = new ArrayList<>();
		attributes.forEach((name, value) -> {
			names.put("#" + name, name);
			values.put(":" + name, value);
			sets.add("#" + name + " = :" + name);
		});
		client.updateItem(r -> r.tableName(table.tableName())
			.key(Map.of(Keys.PK, s(Keys.userPk(user)), Keys.SK, s(Keys.qaSk(qaId))))
			.updateExpression("SET " + String.join(", ", sets))
			.expressionAttributeNames(names)
			.expressionAttributeValues(values));
	}

	private QaSnapshot snapshot(String qaId) {
		return store.find(user, qaId).orElseThrow();
	}

	private QaSnapshot snapshotOf(String qaId, long version) {
		return new QaSnapshot(user, qaId, "q", Domain.TECH, null, Verification.UNVERIFIED, OLD, version, null, null,
				null, null, 0);
	}

	private static AttributeValue s(String value) {
		return AttributeValue.fromS(value);
	}

	private static AttributeValue n(long value) {
		return AttributeValue.fromN(Long.toString(value));
	}

	private static final class FixedEmbedding implements EmbeddingProvider {

		@Override
		public List<Float> embedQuery(String query) {
			throw new UnsupportedOperationException();
		}

		@Override
		public List<Float> embedDocument(String title, String text) {
			return List.of(0.1f, 0.2f);
		}

		@Override
		public String modelId() {
			return MODEL;
		}

		@Override
		public int dimension() {
			return 2;
		}

	}

}
