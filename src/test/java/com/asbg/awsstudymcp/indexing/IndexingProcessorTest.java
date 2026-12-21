package com.asbg.awsstudymcp.indexing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.asbg.awsstudymcp.common.Keys;
import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.qa.QaItem;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.EmbeddingStatus;
import com.asbg.awsstudymcp.qa.enums.Rating;
import com.asbg.awsstudymcp.qa.enums.Source;
import com.asbg.awsstudymcp.qa.enums.Verification;
import com.asbg.awsstudymcp.search.IndexingEvent;
import com.asbg.awsstudymcp.search.IndexingEvent.Op;
import com.asbg.awsstudymcp.search.embedding.EmbeddingException;
import com.asbg.awsstudymcp.search.embedding.EmbeddingProvider;
import com.asbg.awsstudymcp.support.LocalDynamoDb;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient;
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.enhanced.dynamodb.TableSchema;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

class IndexingProcessorTest {

	private static final String MODEL = "gemini-embedding-2";
	private static final Instant NOW = Instant.parse("2026-12-18T03:00:00Z");
	private static final String TABLE = "indexing-test";

	private static DynamoDbClient client;
	private static DynamoDbTable<QaItem> table;

	private final String user = Ulid.next();
	private final FakeEmbedding embedding = new FakeEmbedding();
	private final FakeVectorStore vectors = new FakeVectorStore();
	private QaIndexStore store;
	private IndexingProcessor processor;

	@BeforeAll
	static void startDynamoDb() {
		client = LocalDynamoDb.client();
		table = DynamoDbEnhancedClient.builder().dynamoDbClient(client).build()
			.table(TABLE, TableSchema.fromBean(QaItem.class));
		LocalDynamoDb.createTable(table);
	}

	@org.junit.jupiter.api.BeforeEach
	void setup() {
		store = new QaIndexStore(client, TABLE);
		processor = new IndexingProcessor(store, vectors, embedding, Clock.fixed(NOW, ZoneOffset.UTC));
	}

	@Test
	void UPSERT는_벡터를_저장하고_COMPLETED와_indexedVersion을_기록한다() {
		String qaId = put("S3와 EBS 차이는?", Domain.TECH);

		processor.process(event(Op.UPSERT, qaId), 1);

		QaSnapshot qa = snapshot(qaId);
		assertThat(qa.embeddingStatus()).isEqualTo(EmbeddingStatus.COMPLETED);
		assertThat(qa.indexedVersion()).isEqualTo(1L);
		assertThat(qa.embeddingModel()).isEqualTo(MODEL);
		assertThat(attribute(qaId, "indexedAt").s()).isEqualTo("2026-12-18T03:00:00.000Z");
		assertThat(embedding.calls).containsExactly("Cloud Technology and Services|S3와 EBS 차이는?");
		assertThat(vectors.metadata.get(qaId)).extracting(QaSnapshot::userId, QaSnapshot::version)
			.containsExactly(user, 1L);
	}

	@Test
	void 이미_같은_버전으로_끝난_QA는_다시_임베딩하지_않는다() {
		String qaId = put("q", Domain.TECH);
		processor.process(event(Op.UPSERT, qaId), 1);

		processor.process(event(Op.UPSERT, qaId), 1);
		processor.process(event(Op.UPDATE_META, qaId), 1);

		assertThat(embedding.calls).hasSize(1);
		assertThat(vectors.puts).isEqualTo(1);
	}

	@Test
	void QA가_없으면_벡터를_지우고_끝낸다() {
		String qaId = Ulid.next();
		vectors.stored.put(qaId, List.of(1f));

		processor.process(event(Op.UPSERT, qaId), 1);

		assertThat(vectors.stored).doesNotContainKey(qaId);
		assertThat(embedding.calls).isEmpty();
	}

	@Test
	void 처리_중_평가되면_같은_실행에서_최신_버전으로_다시_쓰고_임베딩은_재사용한다() {
		String qaId = put("q", Domain.TECH);
		vectors.onPut = () -> {
			vectors.onPut = null;
			rate(qaId, Rating.CONFUSED);
		};

		processor.process(event(Op.UPSERT, qaId), 1);

		QaSnapshot qa = snapshot(qaId);
		assertThat(qa.version()).isEqualTo(2L);
		assertThat(qa.indexedVersion()).isEqualTo(2L);
		assertThat(qa.embeddingStatus()).isEqualTo(EmbeddingStatus.COMPLETED);
		assertThat(vectors.metadata.get(qaId).latestFeedback()).isEqualTo(Rating.CONFUSED);
		assertThat(vectors.metadata.get(qaId).version()).isEqualTo(2L);
		assertThat(embedding.calls).hasSize(1);
	}

	@Test
	void version_충돌이_계속되면_메시지를_실패로_돌린다() {
		String qaId = put("q", Domain.TECH);
		vectors.onPut = () -> rate(qaId, Rating.CONFUSED);

		assertThatThrownBy(() -> processor.process(event(Op.UPSERT, qaId), 1))
			.isInstanceOf(IndexingException.class);
		assertThat(vectors.puts).isEqualTo(IndexingProcessor.MAX_VERSION_RETRIES);
	}

	@Test
	void 겹친_이전_버전_작업이_최신_벡터를_덮어써도_최신_내용으로_다시_쓴다() {
		String qaId = put("q", Domain.TECH);
		// 작업 A가 v1로 PROCESSING을 기록하고 임베딩하는 사이, 평가(v2)와 작업 B가 끝까지 처리한다.
		embedding.onEmbed = () -> {
			embedding.onEmbed = null;
			rate(qaId, Rating.CONFUSED);
			processor.process(event(Op.UPDATE_META, qaId), 1);
			assertThat(vectors.metadata.get(qaId).version()).isEqualTo(2L);
		};

		processor.process(event(Op.UPSERT, qaId), 1);

		assertThat(vectors.metadata.get(qaId).version()).isEqualTo(2L);
		assertThat(vectors.metadata.get(qaId).latestFeedback()).isEqualTo(Rating.CONFUSED);
		QaSnapshot qa = snapshot(qaId);
		assertThat(qa.embeddingStatus()).isEqualTo(EmbeddingStatus.COMPLETED);
		assertThat(qa.indexedVersion()).isEqualTo(2L);
	}

	@Test
	void 최신_벡터를_다시_쓰다_실패하면_PENDING으로_돌려_재전달에서_다시_쓴다() {
		String qaId = put("q", Domain.TECH);
		// 작업 B가 v2를 끝낸 뒤 작업 A가 v1 벡터로 덮어쓰고, A의 v2 다시 쓰기는 실패한다.
		embedding.onEmbed = () -> {
			embedding.onEmbed = null;
			rate(qaId, Rating.CONFUSED);
			processor.process(event(Op.UPDATE_META, qaId), 1);
			vectors.onPut = () -> {
				vectors.onPut = null;
				vectors.failure = new RuntimeException("throttled");
			};
		};

		assertThatThrownBy(() -> processor.process(event(Op.UPSERT, qaId), 1)).isInstanceOf(IndexingException.class);
		assertThat(vectors.metadata.get(qaId).version()).isEqualTo(1L);
		assertThat(snapshot(qaId).embeddingStatus()).isEqualTo(EmbeddingStatus.PENDING);

		vectors.failure = null;
		processor.process(event(Op.UPSERT, qaId), 2);

		assertThat(vectors.metadata.get(qaId).version()).isEqualTo(2L);
		QaSnapshot qa = snapshot(qaId);
		assertThat(qa.embeddingStatus()).isEqualTo(EmbeddingStatus.COMPLETED);
		assertThat(qa.indexedVersion()).isEqualTo(2L);
	}

	@Test
	void 최신_벡터를_다시_쓰려고_임베딩하다_실패해도_PENDING으로_돌린다() {
		String qaId = put("q", Domain.TECH);
		// 작업 B가 질문이 바뀐 v2를 끝낸 뒤, 작업 A가 v1 벡터로 덮어쓰고 v2를 새로 임베딩하다 실패한다.
		embedding.onEmbed = () -> {
			embedding.onEmbed = null;
			editQuestion(qaId, "q2");
			processor.process(event(Op.UPSERT, qaId), 1);
			embedding.failure = new EmbeddingException("unavailable", true);
		};

		assertThatThrownBy(() -> processor.process(event(Op.UPSERT, qaId), 1)).isInstanceOf(IndexingException.class);
		assertThat(vectors.metadata.get(qaId).question()).isEqualTo("q");
		assertThat(snapshot(qaId).embeddingStatus()).isEqualTo(EmbeddingStatus.PENDING);

		embedding.failure = null;
		processor.process(event(Op.UPSERT, qaId), 2);

		assertThat(vectors.metadata.get(qaId).question()).isEqualTo("q2");
		assertThat(snapshot(qaId).embeddingStatus()).isEqualTo(EmbeddingStatus.COMPLETED);
	}

	@Test
	void version_충돌이_마지막_수신까지_계속되면_FAILED를_남긴다() {
		String qaId = put("q", Domain.TECH);
		vectors.onPut = () -> rate(qaId, Rating.CONFUSED);

		assertThatThrownBy(() -> processor.process(event(Op.UPSERT, qaId), 3))
			.isInstanceOf(IndexingException.class);
		assertThat(snapshot(qaId).embeddingStatus()).isEqualTo(EmbeddingStatus.FAILED);
		assertThat(attribute(qaId, "embeddingError").s()).isEqualTo("VERSION_CONFLICT");
	}

	@Test
	void FAILED를_기록하지_못하면_메시지를_성공_처리하지_않는다() {
		String qaId = put("q", Domain.TECH);
		embedding.failure = new EmbeddingException("HTTP 401", false);
		QaIndexStore failing = new QaIndexStore(client, TABLE) {
			@Override
			boolean markFailed(QaSnapshot qa, String model, String errorCode) {
				throw new IllegalStateException("DynamoDB 오류");
			}
		};
		IndexingProcessor withFailingStore = new IndexingProcessor(failing, vectors, embedding,
				Clock.fixed(NOW, ZoneOffset.UTC));

		assertThatThrownBy(() -> withFailingStore.process(event(Op.UPSERT, qaId), 1))
			.isInstanceOf(IllegalStateException.class);
		assertThat(snapshot(qaId).embeddingStatus()).isEqualTo(EmbeddingStatus.PROCESSING);
	}

	@Test
	void FAILED_조건이_계속_실패하면_메시지를_다시_전달한다() {
		String qaId = put("q", Domain.TECH);
		embedding.failure = new EmbeddingException("HTTP 401", false);
		QaIndexStore conflicting = new QaIndexStore(client, TABLE) {
			@Override
			boolean markFailed(QaSnapshot qa, String model, String errorCode) {
				return false;
			}
		};
		IndexingProcessor withConflicts = new IndexingProcessor(conflicting, vectors, embedding,
				Clock.fixed(NOW, ZoneOffset.UTC));

		assertThatThrownBy(() -> withConflicts.process(event(Op.UPSERT, qaId), 1))
			.isInstanceOf(IndexingException.class);
	}

	@Test
	void 벡터_저장_뒤_삭제됐으면_벡터를_지운다() {
		String qaId = put("q", Domain.TECH);
		vectors.onPut = () -> table.deleteItem(r -> r.key(k -> k.partitionValue(Keys.userPk(user))
			.sortValue(Keys.qaSk(qaId))));

		processor.process(event(Op.UPSERT, qaId), 1);

		assertThat(vectors.stored).doesNotContainKey(qaId);
	}

	@Test
	void UPDATE_META는_기존_벡터_값을_쓰고_메타데이터_전체를_다시_쓴다() {
		String qaId = put("q", Domain.TECH);
		processor.process(event(Op.UPSERT, qaId), 1);
		rate(qaId, Rating.WRONG);

		processor.process(event(Op.UPDATE_META, qaId), 1);

		assertThat(embedding.calls).hasSize(1);
		QaSnapshot written = vectors.metadata.get(qaId);
		assertThat(written.latestFeedback()).isEqualTo(Rating.WRONG);
		assertThat(written.userId()).isEqualTo(user);
		assertThat(written.domain()).isEqualTo(Domain.TECH);
		assertThat(snapshot(qaId).indexedVersion()).isEqualTo(2L);
	}

	@Test
	void UPDATE_META인데_벡터가_없으면_임베딩해서_만든다() {
		String qaId = put("q", Domain.UNCLASSIFIED);

		processor.process(event(Op.UPDATE_META, qaId), 1);

		assertThat(embedding.calls).containsExactly("null|q");
		assertThat(vectors.stored).containsKey(qaId);
		assertThat(snapshot(qaId).embeddingStatus()).isEqualTo(EmbeddingStatus.COMPLETED);
	}

	@Test
	void 모델이_바뀌면_다시_임베딩한다() {
		String qaId = put("q", Domain.TECH);
		processor.process(event(Op.UPSERT, qaId), 1);
		embedding.model = "gemini-embedding-3";

		processor.process(event(Op.UPDATE_META, qaId), 1);

		assertThat(embedding.calls).hasSize(2);
		assertThat(snapshot(qaId).embeddingModel()).isEqualTo("gemini-embedding-3");
	}

	@Test
	void DELETE는_QA가_없을_때만_벡터를_지운다() {
		String alive = put("q", Domain.TECH);
		String gone = Ulid.next();
		vectors.stored.put(alive, List.of(1f));
		vectors.stored.put(gone, List.of(1f));

		processor.process(event(Op.DELETE, alive), 1);
		processor.process(event(Op.DELETE, gone), 1);
		processor.process(event(Op.DELETE, gone), 1);

		assertThat(vectors.stored).containsOnlyKeys(alive);
	}

	@Test
	void 재시도_불가_임베딩_오류는_FAILED를_남기고_메시지는_성공한다() {
		String qaId = put("q", Domain.TECH);
		embedding.failure = new EmbeddingException("HTTP 400", false);

		processor.process(event(Op.UPSERT, qaId), 1);

		assertThat(snapshot(qaId).embeddingStatus()).isEqualTo(EmbeddingStatus.FAILED);
		assertThat(attribute(qaId, "embeddingError").s()).isEqualTo("EMBEDDING_REJECTED");
	}

	@Test
	void 재시도_가능_오류는_다시_전달하고_마지막_수신에서만_FAILED를_남긴다() {
		String qaId = put("q", Domain.TECH);
		embedding.failure = new EmbeddingException("HTTP 429", true, true, null);

		assertThatThrownBy(() -> processor.process(event(Op.UPSERT, qaId), 2)).isInstanceOf(IndexingException.class);
		assertThat(snapshot(qaId).embeddingStatus()).isEqualTo(EmbeddingStatus.PROCESSING);

		assertThatThrownBy(() -> processor.process(event(Op.UPSERT, qaId), 3)).isInstanceOf(IndexingException.class);
		assertThat(snapshot(qaId).embeddingStatus()).isEqualTo(EmbeddingStatus.FAILED);
		assertThat(attribute(qaId, "embeddingError").s()).isEqualTo("EMBEDDING_RATE_LIMITED");
	}

	@Test
	void AWS_오류도_다시_전달한다() {
		String qaId = put("q", Domain.TECH);
		vectors.failure = new RuntimeException("throttled");

		assertThatThrownBy(() -> processor.process(event(Op.UPSERT, qaId), 3)).isInstanceOf(IndexingException.class);
		assertThat(attribute(qaId, "embeddingError").s()).isEqualTo("AWS_ERROR");
	}

	@Test
	void 성공_뒤에는_embeddingError를_지운다() {
		String qaId = put("q", Domain.TECH);
		embedding.failure = new EmbeddingException("HTTP 400", false);
		processor.process(event(Op.UPSERT, qaId), 1);
		embedding.failure = null;

		processor.process(event(Op.UPSERT, qaId), 1);

		assertThat(snapshot(qaId).embeddingStatus()).isEqualTo(EmbeddingStatus.COMPLETED);
		assertThat(attribute(qaId, "embeddingError")).isNull();
	}

	@Test
	void 같은_버전_같은_모델로_끝난_QA는_PROCESSING이나_FAILED로_되돌리지_않는다() {
		String qaId = put("q", Domain.TECH);
		processor.process(event(Op.UPSERT, qaId), 1);
		QaSnapshot done = snapshot(qaId);

		assertThat(store.markProcessing(done, MODEL)).isFalse();
		assertThat(store.markFailed(done, MODEL, "X")).isFalse();
		assertThat(snapshot(qaId).embeddingStatus()).isEqualTo(EmbeddingStatus.COMPLETED);
	}

	@Test
	void 이전_모델로_끝난_QA의_새_모델_실패는_FAILED로_남는다() {
		String qaId = put("q", Domain.TECH);
		processor.process(event(Op.UPSERT, qaId), 1);

		assertThat(store.markFailed(snapshot(qaId), "gemini-embedding-3", "X")).isTrue();
		assertThat(snapshot(qaId).embeddingStatus()).isEqualTo(EmbeddingStatus.FAILED);
	}

	@Test
	void 임베딩_제목은_도메인_영어_이름이다() {
		assertThat(IndexingProcessor.title(Domain.BILLING)).isEqualTo("Billing, Pricing, and Support");
		assertThat(IndexingProcessor.title(Domain.UNCLASSIFIED)).isNull();
	}

	private String put(String question, Domain domain) {
		String qaId = Ulid.next();
		QaItem item = QaItem.create(user, qaId, domain, Instant.parse("2026-12-01T00:00:00Z"));
		item.setQuestion(question);
		item.setAnswer("a");
		item.setSource(Source.USER);
		item.setVerification(Verification.UNVERIFIED);
		table.putItem(item);
		return qaId;
	}

	// 질문 수정: 질문을 바꾸고 version을 1 올린다.
	private void editQuestion(String qaId, String question) {
		client.updateItem(r -> r.tableName(TABLE)
			.key(key(qaId))
			.updateExpression("SET question = :q, #v = #v + :one")
			.expressionAttributeNames(Map.of("#v", "version"))
			.expressionAttributeValues(Map.of(":q", AttributeValue.fromS(question), ":one",
					AttributeValue.fromN("1"))));
	}

	// ③의 이해도 평가와 같은 방식: 필요한 필드만 바꾸고 version을 1 올린다.
	private void rate(String qaId, Rating rating) {
		client.updateItem(r -> r.tableName(TABLE)
			.key(key(qaId))
			.updateExpression("SET latestFeedback = :f, #v = #v + :one")
			.expressionAttributeNames(Map.of("#v", "version"))
			.expressionAttributeValues(Map.of(":f", AttributeValue.fromS(rating.name()), ":one",
					AttributeValue.fromN("1"))));
	}

	private QaSnapshot snapshot(String qaId) {
		return store.find(user, qaId).orElseThrow();
	}

	private AttributeValue attribute(String qaId, String name) {
		return client.getItem(r -> r.tableName(TABLE).key(key(qaId)).consistentRead(true)).item().get(name);
	}

	private Map<String, AttributeValue> key(String qaId) {
		return Map.of(Keys.PK, AttributeValue.fromS(Keys.userPk(user)), Keys.SK,
				AttributeValue.fromS(Keys.qaSk(qaId)));
	}

	private IndexingEvent event(Op op, String qaId) {
		return IndexingEvent.of(op, user, qaId, NOW);
	}

	private static final class FakeEmbedding implements EmbeddingProvider {

		final List<String> calls = new ArrayList<>();
		String model = MODEL;
		RuntimeException failure;
		Runnable onEmbed;

		@Override
		public List<Float> embedQuery(String query) {
			throw new UnsupportedOperationException();
		}

		@Override
		public List<Float> embedDocument(String title, String text) {
			calls.add(title + "|" + text);
			if (failure != null) {
				throw failure;
			}
			if (onEmbed != null) {
				onEmbed.run();
			}
			return List.of(0.1f, 0.2f);
		}

		@Override
		public String modelId() {
			return model;
		}

		@Override
		public int dimension() {
			return 2;
		}

	}

}
