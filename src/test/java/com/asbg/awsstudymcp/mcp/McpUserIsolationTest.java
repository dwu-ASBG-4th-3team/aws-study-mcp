package com.asbg.awsstudymcp.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;

import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.qa.QaItem;
import com.asbg.awsstudymcp.qa.QaService;
import com.asbg.awsstudymcp.qa.dto.res.QaSummary;
import com.asbg.awsstudymcp.support.LocalDynamoDb;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

// 서로 다른 사용자의 동시 MCP 요청이 섞이지 않는지 실제 HTTP 서버로 확인한다.
// JWT 서명 검증만 바꿔서 토큰 "valid:{sub}"를 sub 사용자의 Access Token으로 해석한다.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"app.auth.cognito.issuer-uri=https://cognito-idp.ap-northeast-2.amazonaws.com/ap-northeast-2_7ivw5PWWi",
		"app.auth.cognito.client-id=" + McpUserIsolationTest.CLIENT_ID,
		"app.auth.mcp.public-url=https://d2wpgxbf6jk67.cloudfront.net/mcp",
		"app.dynamodb.table-name=mcp-isolation-test",
		"app.dynamodb.region=ap-northeast-2"
})
@ActiveProfiles("auth-test")
class McpUserIsolationTest {

	static final String CLIENT_ID = "app-client";
	private static final String VALID_PREFIX = "valid:";
	private static final int SAVES_PER_USER = 25;
	private static final String NOT_FOUND = "[QA_001] 기록을 찾을 수 없습니다.";

	@TestBean
	DynamoDbClient dynamoDbClient;

	@TestBean
	JwtDecoder cognitoJwtDecoder;

	@Autowired
	DynamoDbTable<QaItem> table;

	@Autowired
	QaService qaService;

	@Autowired
	JsonMapper jsonMapper;

	@LocalServerPort
	int port;

	private final HttpClient http = HttpClient.newHttpClient();
	private final ExecutorService executor = Executors.newFixedThreadPool(16);

	static DynamoDbClient dynamoDbClient() {
		return LocalDynamoDb.client();
	}

	static JwtDecoder cognitoJwtDecoder() {
		return token -> {
			if (!token.startsWith(VALID_PREFIX)) {
				throw new BadJwtException("invalid signature");
			}
			return Jwt.withTokenValue(token)
				.header("alg", "RS256")
				.subject(token.substring(VALID_PREFIX.length()))
				.claim("token_use", "access")
				.claim("client_id", CLIENT_ID)
				.claim("aud", "https://d2wpgxbf6jk67.cloudfront.net/mcp")
				.expiresAt(Instant.now().plusSeconds(600))
				.build();
		};
	}

	@BeforeEach
	void createTable() {
		if (!dynamoDbClient.listTables().tableNames().contains(table.tableName())) {
			LocalDynamoDb.createTable(table);
		}
	}

	@AfterEach
	void stopExecutor() {
		executor.shutdownNow();
	}

	@Test
	void concurrentSavesStayWithTheirOwnUser() throws Exception {
		String userA = Ulid.next();
		String userB = Ulid.next();
		List<Callable<Saved>> calls = new ArrayList<>();
		for (int i = 0; i < SAVES_PER_USER; i++) {
			calls.add(saveCall(userA, "A-" + i));
			calls.add(saveCall(userB, "B-" + i));
		}

		List<Saved> saved = runTogether(calls);

		for (Saved s : saved) {
			String other = s.userId().equals(userA) ? userB : userA;
			assertThat(qaService.get(s.userId(), s.qaId()).question()).isEqualTo(s.question());
			assertThat(isError(callTool(other, "delete_qa", Map.of("qaId", s.qaId())))).isTrue();
		}
		assertThat(questionsOf(userA)).hasSize(SAVES_PER_USER).allMatch(q -> q.startsWith("A-"));
		assertThat(questionsOf(userB)).hasSize(SAVES_PER_USER).allMatch(q -> q.startsWith("B-"));
	}

	@Test
	void otherUserCannotRateOrDeleteThroughMcp() throws Exception {
		String owner = Ulid.next();
		String other = Ulid.next();
		String qaId = qaId(callTool(owner, "save_qa", Map.of("question", "q", "answer", "a")));

		JsonNode rate = callTool(other, "rate_answer", Map.of("qaId", qaId, "rating", "WRONG"));
		JsonNode delete = callTool(other, "delete_qa", Map.of("qaId", qaId));

		assertThat(isError(rate)).isTrue();
		assertThat(text(rate)).isEqualTo(NOT_FOUND);
		assertThat(isError(delete)).isTrue();
		assertThat(text(delete)).isEqualTo(NOT_FOUND);
		assertThat(qaService.get(owner, qaId).latestFeedback()).isNull();
		assertThat(questionsOf(other)).isEmpty();
	}

	@Test
	void requestsWithoutValidTokenNeverInheritAnotherUser() throws Exception {
		String user = Ulid.next();
		List<Callable<Integer>> calls = new ArrayList<>();
		for (int i = 0; i < SAVES_PER_USER; i++) {
			String question = "valid-" + i;
			calls.add(() -> status(saveRequest(VALID_PREFIX + user, question)));
			calls.add(() -> status(saveRequest(null, "no-token-" + question)));
			calls.add(() -> status(saveRequest("forged-" + user, "bad-token-" + question)));
		}

		List<Integer> statuses = runTogether(calls);

		// 정상 토큰, 토큰 없음, 잘못된 토큰 순서
		for (int i = 0; i < statuses.size(); i++) {
			assertThat(statuses.get(i)).isEqualTo(i % 3 == 0 ? 200 : 401);
		}
		assertThat(questionsOf(user)).hasSize(SAVES_PER_USER).allMatch(q -> q.startsWith("valid-"));
	}

	private Callable<Saved> saveCall(String userId, String question) {
		return () -> new Saved(userId, question,
				qaId(callTool(userId, "save_qa", Map.of("question", question, "answer", "a"))));
	}

	// 모든 요청이 준비된 뒤 한꺼번에 보내 실제로 겹치게 만든다.
	private <T> List<T> runTogether(List<Callable<T>> calls) throws Exception {
		CountDownLatch start = new CountDownLatch(1);
		List<Future<T>> futures = new ArrayList<>();
		for (Callable<T> call : calls) {
			futures.add(executor.submit(() -> {
				start.await();
				return call.call();
			}));
		}
		start.countDown();
		List<T> results = new ArrayList<>();
		for (Future<T> future : futures) {
			results.add(future.get(30, TimeUnit.SECONDS));
		}
		return results;
	}

	private JsonNode callTool(String userId, String tool, Map<String, Object> arguments) throws Exception {
		HttpResponse<String> response = http.send(request(VALID_PREFIX + userId, tool, arguments),
				HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).isEqualTo(200);
		return jsonMapper.readTree(response.body()).get("result");
	}

	private HttpResponse<String> saveRequest(String token, String question) throws Exception {
		return http.send(request(token, "save_qa", Map.of("question", question, "answer", "a")),
				HttpResponse.BodyHandlers.ofString());
	}

	private HttpRequest request(String token, String tool, Map<String, Object> arguments) {
		String body = jsonMapper.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/call",
				"params", Map.of("name", tool, "arguments", arguments)));
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp"))
			.header("Content-Type", "application/json")
			.header("Accept", "application/json, text/event-stream")
			.POST(HttpRequest.BodyPublishers.ofString(body));
		if (token != null) {
			builder.header("Authorization", "Bearer " + token);
		}
		return builder.build();
	}

	private List<String> questionsOf(String userId) {
		return qaService.list(userId, null, 50, null).items().stream().map(QaSummary::question).toList();
	}

	private static int status(HttpResponse<String> response) {
		return response.statusCode();
	}

	private String qaId(JsonNode result) {
		assertThat(isError(result)).as(text(result)).isFalse();
		return jsonMapper.readTree(text(result)).get("qaId").asString();
	}

	private static boolean isError(JsonNode result) {
		return result.path("isError").asBoolean(false);
	}

	private static String text(JsonNode result) {
		return result.get("content").get(0).get("text").asString();
	}

	private record Saved(String userId, String question, String qaId) {
	}

}
