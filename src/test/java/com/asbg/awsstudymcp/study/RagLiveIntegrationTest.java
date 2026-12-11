package com.asbg.awsstudymcp.study;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@EnabledIfEnvironmentVariable(named = "RUN_RAG_LIVE", matches = "true")
class RagLiveIntegrationTest {

	@Autowired
	private RagAnswerService rag;

	@Test
	void usesExpectedIndexedQaForGeminiAnswer() {
		String userId = requiredEnvironment("RAG_TEST_USER_ID");
		String question = requiredEnvironment("RAG_TEST_QUESTION");
		String expectedQaId = requiredEnvironment("RAG_TEST_QA_ID");

		var answer = rag.generate(userId, question);

		assertFalse(answer.answer().isBlank(), "Gemini 답변은 비어 있지 않아야 합니다.");
		assertTrue(answer.referenceQaIds().contains(expectedQaId),
				"예상한 학습 QA가 검색되어 Gemini 입력 문맥에 포함되어야 합니다.");
		assertTrue(answer.referenceQaIds().containsAll(answer.sources()),
				"답변의 출처는 입력 문맥에 포함된 QA만 사용할 수 있습니다.");
	}

	private static String requiredEnvironment(String name) {
		String value = System.getenv(name);
		assertTrue(value != null && !value.isBlank(), name + " 환경변수가 필요합니다.");
		return value;
	}
}
