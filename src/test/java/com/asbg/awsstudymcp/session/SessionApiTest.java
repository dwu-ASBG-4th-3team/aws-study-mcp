package com.asbg.awsstudymcp.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import com.asbg.awsstudymcp.auth.CurrentUserProvider;
import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.message.MessageService;
import com.asbg.awsstudymcp.qa.QaItem;
import com.asbg.awsstudymcp.support.LocalDynamoDb;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

// HTTP 요청부터 DynamoDB Local까지 확인한다. 사용자만 바꿔 끼운다.
@SpringBootTest(properties = "app.dynamodb.table-name=session-api-test")
@ActiveProfiles("local")
class SessionApiTest {

	private static final String TIMESTAMP = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z";

	@TestBean
	DynamoDbClient dynamoDbClient;

	@MockitoBean
	CurrentUserProvider currentUser;

	@Autowired
	DynamoDbTable<QaItem> table;

	@Autowired
	MessageService messageService;

	@Autowired
	WebApplicationContext context;

	@Autowired
	JsonMapper jsonMapper;

	private MockMvc mvc;
	private String userId;

	static DynamoDbClient dynamoDbClient() {
		return LocalDynamoDb.client();
	}

	@BeforeEach
	void setUp() {
		if (!dynamoDbClient.listTables().tableNames().contains(table.tableName())) {
			LocalDynamoDb.createTable(table);
		}
		mvc = MockMvcBuilders.webAppContextSetup(context).build();
		userId = Ulid.next();
		when(currentUser.currentUserId()).thenReturn(userId);
	}

	@Test
	void createsAndLists() throws Exception {
		JsonNode created = success(post("/api/sessions"));

		assertThat(created.propertyNames()).containsExactlyInAnyOrder("sessionId", "title", "createdAt", "updatedAt");
		assertThat(created.get("title").asString()).isEqualTo("새로운 대화");
		assertThat(created.get("createdAt").asString()).matches(TIMESTAMP);

		JsonNode list = success(get("/api/sessions"));
		assertThat(list.propertyNames()).containsExactlyInAnyOrder("items", "nextCursor");
		assertThat(list.get("nextCursor").isNull()).isTrue();
		assertThat(list.get("items").get(0)).isEqualTo(created);
	}

	@Test
	void returnsDetail() throws Exception {
		String sessionId = createSession();
		messageService.save(userId, sessionId, "질문", "답변", java.util.List.of("qa-1", "qa-2"));

		JsonNode result = success(get("/api/sessions/{id}", sessionId));

		assertThat(result.propertyNames()).containsExactlyInAnyOrder("sessionId", "title", "createdAt", "updatedAt",
				"hasUnrecordedMessages", "messages", "nextCursor");
		assertThat(result.get("hasUnrecordedMessages").asBoolean()).isTrue();
		assertThat(result.get("nextCursor").isNull()).isTrue();
		JsonNode message = result.get("messages").get(0);
		assertThat(message.propertyNames()).containsExactlyInAnyOrder("messageId", "question", "answer",
				"referenceCount", "createdAt");
		assertThat(message.get("referenceCount").asInt()).isEqualTo(2);
		assertThat(message.get("createdAt").asString()).matches(TIMESTAMP);
	}

	@Test
	void renamesAndDeletes() throws Exception {
		String sessionId = createSession();

		JsonNode renamed = success(rename(sessionId, "{\"title\":\"  새 제목  \"}"));
		assertThat(renamed.propertyNames()).containsExactlyInAnyOrder("sessionId", "title", "updatedAt");
		assertThat(renamed.get("title").asString()).isEqualTo("새 제목");

		JsonNode deleted = success(delete("/api/sessions/{id}", sessionId));
		assertThat(deleted.get("sessionId").asString()).isEqualTo(sessionId);
		assertThat(deleted.get("deleted").asBoolean()).isTrue();
		failure(delete("/api/sessions/{id}", sessionId), 404, "SESSION_001");
	}

	@Test
	void otherUsersSessionIsNotFound() throws Exception {
		String sessionId = createSession();
		when(currentUser.currentUserId()).thenReturn(Ulid.next());

		assertThat(success(get("/api/sessions")).get("items")).isEmpty();
		JsonNode body = failure(get("/api/sessions/{id}", sessionId), 404, "SESSION_001");
		assertThat(body.get("message").asString()).isEqualTo("세션을 찾을 수 없습니다.");
		failure(rename(sessionId, "{\"title\":\"t\"}"), 404, "SESSION_001");
		failure(delete("/api/sessions/{id}", sessionId), 404, "SESSION_001");
	}

	@Test
	void abnormalSessionIdIsNotFound() throws Exception {
		failure(get("/api/sessions/{id}", "a#b"), 404, "SESSION_001");
		failure(delete("/api/sessions/{id}", "a".repeat(101)), 404, "SESSION_001");
	}

	@ParameterizedTest
	@ValueSource(strings = { "{", "", "null", "{}", "{\"title\":\"  \"}", "{\"title\":{}}" })
	void rejectsInvalidTitleBody(String body) throws Exception {
		failure(rename(createSession(), body), 400, "COMMON_400");
	}

	@ParameterizedTest
	@ValueSource(strings = { "limit=0", "limit=abc", "cursor=abc" })
	void rejectsInvalidPaging(String query) throws Exception {
		String sessionId = createSession();

		failure(get("/api/sessions?" + query), 400, "COMMON_400");
		failure(get("/api/sessions/" + sessionId + "?" + query), 400, "COMMON_400");
	}

	@Test
	void rejectsUnsupportedContentType() throws Exception {
		failure(patch("/api/sessions/{id}", createSession()).contentType(MediaType.TEXT_PLAIN).content("title"), 415,
				"COMMON_415");
	}

	private String createSession() throws Exception {
		return success(post("/api/sessions")).get("sessionId").asString();
	}

	private static MockHttpServletRequestBuilder rename(String sessionId, String body) {
		return patch("/api/sessions/{id}", sessionId).contentType(MediaType.APPLICATION_JSON).content(body);
	}

	private JsonNode success(MockHttpServletRequestBuilder request) throws Exception {
		JsonNode body = call(request, 200);
		assertThat(body.get("isSuccess").asBoolean()).isTrue();
		assertThat(body.get("code").asString()).isEqualTo("COMMON_200");
		return body.get("result");
	}

	private JsonNode failure(MockHttpServletRequestBuilder request, int status, String code) throws Exception {
		JsonNode body = call(request, status);
		assertThat(body.get("isSuccess").asBoolean()).isFalse();
		assertThat(body.get("code").asString()).isEqualTo(code);
		assertThat(body.get("result").isNull()).isTrue();
		return body;
	}

	private JsonNode call(MockHttpServletRequestBuilder request, int status) throws Exception {
		var response = mvc.perform(request).andReturn().getResponse();
		assertThat(response.getStatus()).isEqualTo(status);
		return jsonMapper.readTree(response.getContentAsString(StandardCharsets.UTF_8));
	}

}
