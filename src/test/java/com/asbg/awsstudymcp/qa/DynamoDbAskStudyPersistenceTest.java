package com.asbg.awsstudymcp.qa;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.common.ErrorCode;
import com.asbg.awsstudymcp.common.Keys;
import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.idempotency.IdempotencyItem;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.EmbeddingStatus;
import com.asbg.awsstudymcp.qa.enums.Source;
import com.asbg.awsstudymcp.qa.enums.Verification;
import com.asbg.awsstudymcp.qa.exception.QaErrorCode;
import com.asbg.awsstudymcp.search.IndexingPublisher;
import com.asbg.awsstudymcp.study.AskStudyPersistence.GeneratedQa;
import com.asbg.awsstudymcp.study.AskStudyService;
import com.asbg.awsstudymcp.support.LocalDynamoDb;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient;
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.enhanced.dynamodb.TableSchema;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

class DynamoDbAskStudyPersistenceTest {

	private static final String TABLE = "ask-study-test";
	private static final Instant NOW = Instant.parse("2026-11-27T07:12:30.123456Z");

	private static DynamoDbClient dynamoDb;
	private static DynamoDbEnhancedClient enhanced;
	private static DynamoDbTable<QaItem> table;

	private final String user = Ulid.next();
	private final IndexingPublisher publisher = mock(IndexingPublisher.class);

	@BeforeAll
	static void startDynamoDb() {
		dynamoDb = LocalDynamoDb.client();
		enhanced = DynamoDbEnhancedClient.builder().dynamoDbClient(dynamoDb).build();
		table = enhanced.table(TABLE, TableSchema.fromBean(QaItem.class));
		LocalDynamoDb.createTable(table);
	}

	@Test
	void savesQaAndResultTogether() {
		var response = save(NOW, "S3는?", "key-1", () -> generated());

		QaItem saved = repository().find(user, response.qaId()).orElseThrow();
		assertThat(saved.getQuestion()).isEqualTo("S3는?");
		assertThat(saved.getAnswer()).isEqualTo("객체 스토리지");
		assertThat(saved.getSessionId()).isNull();
		assertThat(saved.getSource()).isEqualTo(Source.INTERNAL_AI);
		assertThat(saved.getEmbeddingStatus()).isEqualTo(EmbeddingStatus.PENDING);
		assertThat(saved.getVersion()).isEqualTo(1);
		assertThat(response).isEqualTo(new AskStudyService.Response(saved.getQaId(), "객체 스토리지", Domain.TECH,
				List.of("ref-1"), Verification.UNVERIFIED, 2));
		assertThat(key("key-1")).containsOnlyKeys("PK", "SK", "userId", "key", "qaId", "questionHash", "sources",
				"expiresAt");
		assertThat(key("key-1").get("expiresAt").n()).isEqualTo(String.valueOf(NOW.getEpochSecond() + 86_400));
		verify(publisher).upsert(user, saved.getQaId());
	}

	@Test
	void replayReturnsSameResponseWithoutGenerating() {
		var first = save(NOW, "S3는?", "key-1", () -> generated());

		assertThat(save(NOW.plusSeconds(60), "S3는?", "key-1", mustNotGenerate())).isEqualTo(first);
		assertThat(qaCount()).isEqualTo(1);
		verify(publisher, times(1)).upsert(user, first.qaId());
	}

	@Test
	void differentQuestionConflicts() {
		save(NOW, "S3는?", "key-1", () -> generated());

		assertError(() -> save(NOW, "IAM은?", "key-1", mustNotGenerate()), CommonErrorCode.CONFLICT);
	}

	@Test
	void keyOfOtherSaveKindConflicts() {
		enhanced.table(TABLE, TableSchema.fromBean(IdempotencyItem.class))
			.putItem(IdempotencyItem.forSingle(user, "key-1", Ulid.next(), NOW));

		assertError(() -> save(NOW, "S3는?", "key-1", mustNotGenerate()), CommonErrorCode.CONFLICT);
	}

	@Test
	void requestInProgressConflicts() {
		save(NOW, "S3는?", "key-1", () -> {
			assertError(() -> save(NOW, "S3는?", "key-1", mustNotGenerate()), CommonErrorCode.CONFLICT);
			return generated();
		});

		assertThat(qaCount()).isEqualTo(1);
	}

	@Test
	void failedGenerationReleasesKey() {
		var failure = new ApiException(CommonErrorCode.RATE_LIMITED);

		assertThatThrownBy(() -> save(NOW, "S3는?", "key-1", () -> {
			throw failure;
		})).isSameAs(failure);

		assertThat(key("key-1")).isEmpty();
		assertThat(qaCount()).isZero();
		verifyNoInteractions(publisher);
		save(NOW, "S3는?", "key-1", () -> generated());
		assertThat(qaCount()).isEqualTo(1);
	}

	// 서버가 멈춰 남은 선점은 LEASE가 지나면 가져갈 수 있고, 늦게 끝난 쪽은 저장하지 못한다.
	@Test
	void expiredClaimIsTakenOverAndLateRequestSavesNothing() {
		var winner = new AskStudyService.Response[1];
		Instant later = NOW.plus(DynamoDbAskStudyPersistence.LEASE);

		assertError(() -> save(NOW, "S3는?", "key-1", () -> {
			winner[0] = save(later, "S3는?", "key-1", () -> generated());
			return generated();
		}), CommonErrorCode.CONFLICT);

		assertThat(qaCount()).isEqualTo(1);
		assertThat(key("key-1").get("qaId").s()).isEqualTo(winner[0].qaId());
		verify(publisher, times(1)).upsert(user, winner[0].qaId());
	}

	@Test
	void deletedResultIsNotRecreated() {
		var first = save(NOW, "S3는?", "key-1", () -> generated());
		repository().delete(user, first.qaId());

		assertError(() -> save(NOW, "S3는?", "key-1", mustNotGenerate()), QaErrorCode.IDEMPOTENT_QA_DELETED);
		assertThat(qaCount()).isZero();
	}

	@Test
	void withoutKeyAlwaysSavesNewRecord() {
		var first = save(NOW, "S3는?", null, () -> generated());
		var second = save(NOW, "S3는?", null, () -> generated());

		assertThat(second.qaId()).isNotEqualTo(first.qaId());
		assertThat(qaCount()).isEqualTo(2);
		verify(publisher).upsert(user, second.qaId());
		verify(publisher, never()).delete(user, second.qaId());
	}

	private AskStudyService.Response save(Instant now, String question, String key, Supplier<GeneratedQa> generate) {
		var provider = new StaticListableBeanFactory(Map.of("publisher", publisher))
			.getBeanProvider(IndexingPublisher.class);
		return new DynamoDbAskStudyPersistence(dynamoDb, table, repository(), provider,
				Clock.fixed(now, ZoneOffset.UTC)).save(user, question, key, generate);
	}

	private static DynamoDbQaRepository repository() {
		return new DynamoDbQaRepository(enhanced, dynamoDb, table);
	}

	private static GeneratedQa generated() {
		return new GeneratedQa("객체 스토리지", Domain.TECH, List.of("s3"), "s3", Source.INTERNAL_AI,
				Verification.UNVERIFIED, List.of("ref-1"), 2);
	}

	private static Supplier<GeneratedQa> mustNotGenerate() {
		return () -> {
			throw new AssertionError("generate를 호출하면 안 됩니다.");
		};
	}

	private Map<String, AttributeValue> key(String key) {
		return dynamoDb.getItem(r -> r.tableName(TABLE)
			.key(Map.of(Keys.PK, AttributeValue.fromS(Keys.userPk(user)), Keys.SK,
					AttributeValue.fromS(Keys.idempotencySk(key))))
			.consistentRead(true)).item();
	}

	private int qaCount() {
		return repository().findPage(user, null, null, 50).items().size();
	}

	private static void assertError(ThrowingCallable call, ErrorCode code) {
		assertThatThrownBy(call)
			.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(code));
	}

}
