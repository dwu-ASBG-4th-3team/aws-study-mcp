package com.asbg.awsstudymcp.study;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import com.asbg.awsstudymcp.auth.CurrentUserProvider;
import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.mcp.StudyTools;
import com.asbg.awsstudymcp.message.MessageService;
import com.asbg.awsstudymcp.qa.QaItem;
import com.asbg.awsstudymcp.qa.QaRepository;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Verification;
import com.asbg.awsstudymcp.search.VectorSearchClient;
import com.asbg.awsstudymcp.search.embedding.EmbeddingProvider;
import com.asbg.awsstudymcp.session.SessionService;
import com.asbg.awsstudymcp.support.LocalDynamoDb;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"app.dynamodb.table-name=web-study-integration-test", "app.study.mcp.enabled=true"})
@ActiveProfiles("local")
class WebStudyIntegrationTest {

	@TestBean DynamoDbClient dynamoDbClient;
	@MockitoBean CurrentUserProvider currentUser;
	@MockitoBean GenerationProvider generation;
	@MockitoBean EmbeddingProvider embeddings;
	@MockitoBean VectorSearchClient vectors;
	@MockitoBean AskStudyPersistence qaStorage;
	@MockitoBean RecordedStudyPersistence recordStorage;
	@Autowired StudyTools studyTools;

	@Autowired DynamoDbTable<QaItem> table;
	@Autowired SessionService sessions;
	@Autowired MessageService messages;
	@Autowired QaRepository qaRepository;
	@Autowired WebApplicationContext context;

	private MockMvc mvc;
	private String userId;
	private String sessionId;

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
		sessionId = sessions.create(userId).sessionId();
		when(currentUser.currentUserId()).thenReturn(userId);
		when(embeddings.embedQuery(anyString())).thenReturn(List.of(0.1f, 0.2f));
		when(vectors.query(anyList(), anyInt(), any())).thenReturn(List.of());
	}

	@Test
	void savesOnlyAMessageAndExposesItToRecordStudy() throws Exception {
		for (int turn = 1; turn <= 6; turn++) {
			messages.save(userId, sessionId, "이전 질문 " + turn, "이전 답변 " + turn, List.of());
		}
		String otherSession = sessions.create(userId).sessionId();
		messages.save(userId, otherSession, "다른 세션 질문", "다른 세션 답변", List.of());

		var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
		when(generation.generate(anyString(), anyString())).thenAnswer(call -> {
			String prompt = call.getArgument(1);
			var recent = mapper.readTree(prompt).path("recentMessages");
			assertTrue(recent.isArray());
			assertEquals(5, recent.size());
			for (int index = 0; index < recent.size(); index++) {
				int turn = index + 2;
				assertEquals("이전 질문 " + turn, recent.get(index).path("question").asText());
				assertEquals("이전 답변 " + turn, recent.get(index).path("answer").asText());
			}
			return """
				{"answer":"S3는 객체 스토리지예요.","domain":"TECH","tags":["s3"],
				 "primaryTag":"s3","sources":[]}
				""";
		});

		mvc.perform(post("/api/sessions/{sessionId}/messages", sessionId)
				.contentType(MediaType.APPLICATION_JSON).content("""
					{"question":"S3가 뭐야?"}
					"""))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.code").value("COMMON_200"))
			.andExpect(jsonPath("$.result.answer").value("S3는 객체 스토리지예요."))
			.andExpect(jsonPath("$.result.referenceCount").value(0));

		var unrecorded = messages.findUnrecorded(userId, sessionId);
		assertNull(unrecorded.lastRecordedMessageId());
		assertEquals(7, unrecorded.messages().size());
		assertEquals("S3가 뭐야?", unrecorded.messages().getLast().getQuestion());
		assertTrue(qaRepository.findPage(userId, null, null, 10).items().isEmpty());
	}

	@Test
	void sendsFullSearchReferenceAndStoresItsIdOnce() throws Exception {
		String qaId = Ulid.next();
		String originalAnswer = "S3는 객체 스토리지입니다. ".repeat(40) + "백업에도 활용합니다.";
		var qa = QaItem.create(userId, qaId, Domain.TECH, Instant.now());
		qa.setQuestion("S3는 어떤 스토리지인가요?");
		qa.setAnswer(originalAnswer);
		qa.setVerification(Verification.UNVERIFIED);
		table.putItem(qa);
		when(vectors.query(anyList(), anyInt(), any())).thenReturn(List.of(
				new VectorSearchClient.VectorMatch(qaId, 0.99),
				new VectorSearchClient.VectorMatch(qaId, 0.98),
				new VectorSearchClient.VectorMatch(Ulid.next(), 0.97)));

		var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
		when(generation.generate(anyString(), anyString())).thenAnswer(call -> {
			String prompt = call.getArgument(1);
			var references = mapper.readTree(prompt).path("references");
			assertEquals(1, references.size());
			var reference = references.get(0);
			assertEquals(qaId, reference.path("qaId").asText());
			assertEquals(originalAnswer, reference.path("answer").asText());
			assertEquals("UNVERIFIED", reference.path("verification").asText());
			return """
				{"answer":"객체 스토리지를 사용합니다.","domain":"TECH","sources":[]}
				""";
		});

		mvc.perform(post("/api/sessions/{sessionId}/messages", sessionId)
				.contentType(MediaType.APPLICATION_JSON).content("""
					{"question":"S3는 무엇에 쓰나요?"}
					"""))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.result.referenceCount").value(1))
			.andExpect(jsonPath("$.result.referenceQaIds").doesNotExist());

		var stored = messages.findUnrecorded(userId, sessionId).messages().getFirst();
		assertEquals(List.of(qaId), stored.getReferenceQaIds());
		assertEquals(1, qaRepository.findPage(userId, null, null, 10).items().size());
	}

	@Test
	void cancellingDuringGenerationPreventsMessageAndSessionUpdate() throws Exception {
		var generationStarted = new java.util.concurrent.CountDownLatch(1);
		var resumeGeneration = new java.util.concurrent.CountDownLatch(1);
		String requestId = java.util.UUID.randomUUID().toString();
		var previous = sessions.get(userId, sessionId, null, null);
		when(generation.generate(anyString(), anyString())).thenAnswer(call -> {
			generationStarted.countDown();
			assertTrue(resumeGeneration.await(10, java.util.concurrent.TimeUnit.SECONDS));
			return """
				{"answer":"객체 스토리지예요.","sources":[]}
				""";
		});

		try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
			var answer = executor.submit(() -> mvc.perform(post("/api/sessions/{sessionId}/messages", sessionId)
					.contentType(MediaType.APPLICATION_JSON)
					.content("""
						{"question":"S3가 뭐야?","requestId":"%s"}
						""".formatted(requestId))));
			try {
				assertTrue(generationStarted.await(10, java.util.concurrent.TimeUnit.SECONDS));
				mvc.perform(post("/api/sessions/{sessionId}/messages/{requestId}/cancel", sessionId, requestId))
					.andExpect(status().isOk()).andExpect(jsonPath("$.result").value(true));
			} finally {
				resumeGeneration.countDown();
			}
			answer.get(10, java.util.concurrent.TimeUnit.SECONDS).andExpect(status().isConflict());
		}
		assertTrue(messages.findRecent(userId, sessionId).isEmpty());
		assertEquals(previous, sessions.get(userId, sessionId, null, null));
	}

	@Test
	void cancellationCanArriveBeforeQuestionAndCannotCancelAnotherUsersAnswer() throws Exception {
		String requestId = java.util.UUID.randomUUID().toString();
		String otherUser = Ulid.next();
		String otherSession = sessions.create(otherUser).sessionId();
		mvc.perform(post("/api/sessions/{sessionId}/messages/{requestId}/cancel", otherSession, requestId))
			.andExpect(status().isNotFound());
		for (int attempt = 0; attempt < 2; attempt++) {
			mvc.perform(post("/api/sessions/{sessionId}/messages/{requestId}/cancel", sessionId, requestId))
				.andExpect(status().isOk());
		}
		when(generation.generate(anyString(), anyString())).thenReturn("""
			{"answer":"객체 스토리지예요.","sources":[]}
			""");
		mvc.perform(post("/api/sessions/{sessionId}/messages", sessionId)
				.contentType(MediaType.APPLICATION_JSON)
				.content("""
					{"question":"S3가 뭐야?","requestId":"%s"}
					""".formatted(requestId))).andExpect(status().isConflict());
		assertTrue(messages.findRecent(userId, sessionId).isEmpty());
	}

	@Test
	void cancellationAfterCommitReturnsConflictAndKeepsMessage() throws Exception {
		String requestId = java.util.UUID.randomUUID().toString();
		when(generation.generate(anyString(), anyString())).thenReturn("""
			{"answer":"객체 스토리지예요.","sources":[]}
			""");
		mvc.perform(post("/api/sessions/{sessionId}/messages", sessionId)
				.contentType(MediaType.APPLICATION_JSON)
				.content("""
					{"question":"S3가 뭐야?","requestId":"%s"}
					""".formatted(requestId))).andExpect(status().isOk());

		mvc.perform(post("/api/sessions/{sessionId}/messages/{requestId}/cancel", sessionId, requestId))
			.andExpect(status().isConflict());
		assertEquals(1, messages.findRecent(userId, sessionId).size());
	}

	@Test
	void rejectsQuestionForAnotherUsersSessionBeforeSearchOrGeneration() throws Exception {
		String ownerId = Ulid.next();
		String privateSession = sessions.create(ownerId).sessionId();
		var previous = sessions.get(ownerId, privateSession, null, null);

		mvc.perform(post("/api/sessions/{sessionId}/messages", privateSession)
				.contentType(MediaType.APPLICATION_JSON).content("""
					{"question":"S3가 뭐야?"}
					"""))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value("SESSION_001"));

		org.mockito.Mockito.verifyNoInteractions(embeddings, vectors, generation);
		assertEquals(previous, sessions.get(ownerId, privateSession, null, null));
		assertTrue(messages.findUnrecorded(ownerId, privateSession).messages().isEmpty());
	}

	@Test
	void rejectsRecordingAnotherUsersSessionBeforeSummary() throws Exception {
		String ownerId = Ulid.next();
		String privateSession = sessions.create(ownerId).sessionId();
		var original = messages.save(ownerId, privateSession, "S3가 뭐야?", "객체 스토리지예요.", List.of());
		var previous = sessions.get(ownerId, privateSession, null, null);
		when(recordStorage.save(eq(userId), eq(privateSession), eq("private-session-key"), any()))
			.thenAnswer(call -> {
				java.util.function.Supplier<RecordedStudyPersistence.Batch> prepare = call.getArgument(3);
				prepare.get();
				throw new AssertionError("타인 세션의 대화는 저장용 QA로 만들 수 없습니다.");
			});

		mvc.perform(post("/api/sessions/{sessionId}/records", privateSession)
				.contentType(MediaType.APPLICATION_JSON).content("""
					{"idempotencyKey":"private-session-key"}
					"""))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value("SESSION_001"));

		org.mockito.Mockito.verifyNoInteractions(generation);
		assertEquals(previous, sessions.get(ownerId, privateSession, null, null));
		var unrecorded = messages.findUnrecorded(ownerId, privateSession);
		assertNull(unrecorded.lastRecordedMessageId());
		assertEquals(1, unrecorded.messages().size());
		assertEquals(original.getMessageId(), unrecorded.messages().getFirst().getMessageId());
	}

	@Test
	void recordEndpointReturnsCreatedQaIdsAndCountsDistinctReferencesAcrossMessages() throws Exception {
		String storageQa = Ulid.next();
		String iamQa = Ulid.next();
		messages.save(userId, sessionId, "S3가 뭐야?", "객체 스토리지예요.", List.of(storageQa));
		var last = messages.save(userId, sessionId, "S3 접근에 IAM 역할을 쓰는 이유는?",
				"임시 자격 증명을 사용할 수 있어요.", List.of(storageQa, iamQa));
		when(generation.generate(anyString(), anyString())).thenReturn("""
			{"records":[
			  {"question":"S3란?","answer":"객체 스토리지","domain":"TECH","tags":["s3"],"primaryTag":"s3"},
			  {"question":"IAM 역할을 쓰는 이유는?","answer":"임시 자격 증명","domain":"SECURITY",
			   "tags":["iam"],"primaryTag":"iam"}
			]}
			""");
		when(recordStorage.save(eq(userId), eq(sessionId), eq("record-retry-key"), any()))
			.thenAnswer(call -> {
				java.util.function.Supplier<RecordedStudyPersistence.Batch> prepare = call.getArgument(3);
				var batch = prepare.get();
				assertEquals(last.getMessageId(), batch.lastMessageId());
				assertEquals(List.of(2, 2), batch.records().stream()
						.map(RecordedStudyPersistence.GeneratedQa::referenceCount).toList());
				return List.of("saved-storage-qa", "saved-iam-qa");
			});

		mvc.perform(post("/api/sessions/{sessionId}/records", sessionId)
				.contentType(MediaType.APPLICATION_JSON).content("""
					{"idempotencyKey":"record-retry-key"}
					"""))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.isSuccess").value(true))
			.andExpect(jsonPath("$.code").value("COMMON_200"))
			.andExpect(jsonPath("$.result.qaIds[0]").value("saved-storage-qa"))
			.andExpect(jsonPath("$.result.qaIds[1]").value("saved-iam-qa"));
	}

	@Test
	void recordEndpointReturnsDistinctErrorWhenThereAreNoNewMessages() throws Exception {
		when(recordStorage.save(eq(userId), eq(sessionId), eq("empty-key"), any()))
			.thenAnswer(call -> {
				java.util.function.Supplier<RecordedStudyPersistence.Batch> prepare = call.getArgument(3);
				prepare.get();
				throw new AssertionError("빈 세션에서 저장 요청을 만들면 안 됩니다.");
			});

		mvc.perform(post("/api/sessions/{sessionId}/records", sessionId)
				.contentType(MediaType.APPLICATION_JSON).content("""
					{"idempotencyKey":"empty-key"}
					"""))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.isSuccess").value(false))
			.andExpect(jsonPath("$.code").value("NO_NEW_MESSAGES"))
			.andExpect(jsonPath("$.result").value(org.hamcrest.Matchers.nullValue()));

		org.mockito.Mockito.verifyNoInteractions(generation);
	}

	@ParameterizedTest
	@CsvSource({"AI_RATE_LIMITED, 429, COMMON_429", "AI_GENERATION_FAILED, 500, COMMON_500"})
	void summaryFailureKeepsMessagesAvailableForRetry(
			GenerationException.Code error, int httpStatus, String responseCode) throws Exception {
		var message = messages.save(userId, sessionId, "S3가 뭐야?", "객체 스토리지예요.", List.of());
		var previous = sessions.get(userId, sessionId, null, null);
		var previousBoundary = messages.findUnrecorded(userId, sessionId).lastRecordedMessageId();
		when(generation.generate(anyString(), anyString())).thenThrow(new GenerationException(error, "test failure"));
		when(recordStorage.save(eq(userId), eq(sessionId), eq("record-retry-key"), any()))
			.thenAnswer(call -> {
				java.util.function.Supplier<RecordedStudyPersistence.Batch> prepare = call.getArgument(3);
				prepare.get();
				throw new AssertionError("요약에 실패하면 저장할 QA 묶음을 반환하면 안 됩니다.");
			});

		mvc.perform(post("/api/sessions/{sessionId}/records", sessionId)
				.contentType(MediaType.APPLICATION_JSON).content("""
					{"idempotencyKey":"record-retry-key"}
					"""))
			.andExpect(status().is(httpStatus))
			.andExpect(jsonPath("$.code").value(responseCode));

		var unrecorded = messages.findUnrecorded(userId, sessionId);
		assertEquals(previous, sessions.get(userId, sessionId, null, null));
		assertEquals(previousBoundary, unrecorded.lastRecordedMessageId());
		assertEquals(List.of(message.getMessageId()), unrecorded.messages().stream()
				.map(com.asbg.awsstudymcp.message.MessageItem::getMessageId).toList());
		assertTrue(qaRepository.findPage(userId, null, null, 10).items().isEmpty());
	}

	@Test
	void mcpAskStudyReusesStoredResultWithoutSearchingOrGeneratingAgain() {
		when(generation.generate(anyString(), anyString())).thenReturn("""
			{"answer":"S3는 객체 스토리지예요.","domain":"TECH","tags":["s3"],
			 "primaryTag":"s3","sources":[]}
			""");
		var stored = new AskStudyService.Response("stored-qa", "S3는 객체 스토리지예요.",
				Domain.TECH, List.of(), Verification.UNVERIFIED, 0);
		when(qaStorage.save(eq(userId), eq("S3가 뭐야?"), eq("mcp-retry-key"), any()))
			.thenAnswer(call -> {
				java.util.function.Supplier<AskStudyPersistence.GeneratedQa> generate = call.getArgument(3);
				var qa = generate.get();
				assertEquals(com.asbg.awsstudymcp.qa.enums.Source.INTERNAL_AI, qa.source());
				assertEquals(Verification.UNVERIFIED, qa.verification());
				assertEquals(stored.answer(), qa.answer());
				return stored;
			})
			.thenReturn(stored);

		var first = studyTools.askStudy("S3가 뭐야?", "mcp-retry-key");
		var retry = studyTools.askStudy("S3가 뭐야?", "mcp-retry-key");

		assertEquals(Boolean.FALSE, first.isError());
		assertEquals(Boolean.FALSE, retry.isError());
		assertEquals("stored-qa", ((java.util.Map<?, ?>) first.structuredContent()).get("qaId"));
		assertEquals(first.structuredContent(), retry.structuredContent());
		org.mockito.Mockito.verify(embeddings).embedQuery(anyString());
		org.mockito.Mockito.verify(vectors).query(anyList(), anyInt(), any());
		org.mockito.Mockito.verify(generation).generate(anyString(), anyString());
		assertTrue(messages.findUnrecorded(userId, sessionId).messages().isEmpty());
	}

	@ParameterizedTest
	@CsvSource({"AI_RATE_LIMITED, COMMON_429", "AI_GENERATION_FAILED, COMMON_500"})
	void mcpReportsGenerationFailureWithoutPreparingARecord(
			GenerationException.Code error, String responseCode) {
		String question = "S3가 뭐야?";
		when(generation.generate(anyString(), anyString())).thenThrow(new GenerationException(error, "test failure"));
		when(qaStorage.save(eq(userId), eq(question), eq("mcp-retry-key"), any()))
			.thenAnswer(call -> {
				java.util.function.Supplier<AskStudyPersistence.GeneratedQa> generate = call.getArgument(3);
				generate.get();
				throw new AssertionError("답변 생성이 실패하면 저장용 QA를 반환하면 안 됩니다.");
			});

		var result = studyTools.askStudy(question, "mcp-retry-key");

		assertEquals(Boolean.TRUE, result.isError());
		var response = (java.util.Map<?, ?>) result.structuredContent();
		assertEquals(responseCode, response.get("code"));
		assertFalse(response.containsKey("qaId"));
		assertTrue(qaRepository.findPage(userId, null, null, 10).items().isEmpty());
	}

	@ParameterizedTest
	@ValueSource(ints = {0, 20_001})
	void invalidModelResponseDoesNotChangeSessionOrStoreData(int answerLength) throws Exception {
		var previous = sessions.get(userId, sessionId, null, null);
		String answer = "가".repeat(answerLength);
		when(generation.generate(anyString(), anyString())).thenReturn("{\"answer\":\"" + answer + "\"}");

		mvc.perform(post("/api/sessions/{sessionId}/messages", sessionId)
				.contentType(MediaType.APPLICATION_JSON).content("""
					{"question":"S3가 뭐야?"}
					"""))
			.andExpect(status().isInternalServerError())
			.andExpect(jsonPath("$.code").value("COMMON_500"));

		assertEquals(previous, sessions.get(userId, sessionId, null, null));
		assertTrue(messages.findUnrecorded(userId, sessionId).messages().isEmpty());
		assertTrue(qaRepository.findPage(userId, null, null, 10).items().isEmpty());
	}

	@ParameterizedTest
	@CsvSource({"AI_RATE_LIMITED, 429, COMMON_429", "AI_GENERATION_FAILED, 500, COMMON_500"})
	void generationFailureDoesNotChangeSessionOrStoreData(
			GenerationException.Code error, int httpStatus, String responseCode) throws Exception {
		var previous = sessions.get(userId, sessionId, null, null);
		when(generation.generate(anyString(), anyString())).thenThrow(new GenerationException(
				error, "test failure"));

		mvc.perform(post("/api/sessions/{sessionId}/messages", sessionId)
				.contentType(MediaType.APPLICATION_JSON).content("""
					{"question":"S3가 뭐야?"}
					"""))
			.andExpect(status().is(httpStatus))
			.andExpect(jsonPath("$.code").value(responseCode));

		assertEquals(previous, sessions.get(userId, sessionId, null, null));
		assertTrue(messages.findUnrecorded(userId, sessionId).messages().isEmpty());
		assertTrue(qaRepository.findPage(userId, null, null, 10).items().isEmpty());
	}
}
