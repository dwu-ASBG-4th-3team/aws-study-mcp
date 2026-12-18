package com.asbg.awsstudymcp.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.qa.DynamoDbQaRepository;
import com.asbg.awsstudymcp.qa.QaItem;
import com.asbg.awsstudymcp.qa.QaService;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Rating;
import com.asbg.awsstudymcp.search.IndexingPublisher;
import com.asbg.awsstudymcp.support.LocalDynamoDb;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient;
import software.amazon.awssdk.enhanced.dynamodb.TableSchema;
import tools.jackson.databind.json.JsonMapper;

// MCP 도구부터 DynamoDB Local까지 확인한다.
class QaToolsSaveTest {

	private static final JsonMapper JSON = JsonMapper.builder().build();
	private static QaService service;

	private final AtomicReference<String> userId = new AtomicReference<>(Ulid.next());
	private final QaTools tools = new QaTools(service, userId::get, JSON);

	@BeforeAll
	static void startDynamoDb() {
		var dynamoDb = LocalDynamoDb.client();
		var enhanced = DynamoDbEnhancedClient.builder().dynamoDbClient(dynamoDb).build();
		var table = enhanced.table("qa-tools-test", TableSchema.fromBean(QaItem.class));
		LocalDynamoDb.createTable(table);
		service = new QaService(new DynamoDbQaRepository(enhanced, dynamoDb, table), mock(IndexingPublisher.class));
	}

	@Test
	void retryReturnsSameResponse() {
		CallToolResult first = save("q", "key-1");
		CallToolResult second = save("q", "key-1");

		assertThat(first.isError()).isNotEqualTo(Boolean.TRUE);
		assertThat(second.isError()).isNotEqualTo(Boolean.TRUE);
		assertThat(JSON.readTree(text(first)).propertyNames()).containsExactlyInAnyOrder("qaId", "embeddingStatus",
				"createdAt");
		assertThat(text(second)).isEqualTo(text(first));
		assertThat(service.list(userId.get(), null, null, null).items()).hasSize(1);
	}

	@Test
	void differentContentIsError() {
		save("q", "key-1");

		assertError(save("다른 질문", "key-1"), "[COMMON_409] 같은 idempotencyKey로 다른 내용을 저장할 수 없습니다.");
	}

	@Test
	void deletedRecordIsError() {
		String qaId = qaId(save("q", "key-1"));
		tools.deleteQa(qaId);

		assertError(save("q", "key-1"),
				"[QA_002] 이 요청으로 저장한 기록은 삭제되었습니다. 다시 저장하려면 새 idempotencyKey를 사용하세요.");
	}

	@Test
	void invalidKeyIsError() {
		assertError(save("q", ""), "[COMMON_400] idempotencyKey는 공백 없이 1~128자여야 합니다.");
	}

	@Test
	void otherUsersRecordIsNotFound() {
		String owner = userId.get();
		String qaId = qaId(save("q", null));
		userId.set(Ulid.next());

		assertError(tools.rateAnswer(qaId, Rating.WRONG), "[QA_001] 기록을 찾을 수 없습니다.");
		assertError(tools.deleteQa(qaId), "[QA_001] 기록을 찾을 수 없습니다.");
		assertThat(service.get(owner, qaId).latestFeedback()).isNull();
	}

	private CallToolResult save(String question, String key) {
		return tools.saveQa(question, "a", Domain.TECH, List.of("iam"), key);
	}

	private static String qaId(CallToolResult result) {
		return JSON.readTree(text(result)).get("qaId").asString();
	}

	private static String text(CallToolResult result) {
		return ((TextContent) result.content().getFirst()).text();
	}

	private static void assertError(CallToolResult result, String expected) {
		assertThat(result.isError()).isTrue();
		assertThat(text(result)).isEqualTo(expected);
	}

}
