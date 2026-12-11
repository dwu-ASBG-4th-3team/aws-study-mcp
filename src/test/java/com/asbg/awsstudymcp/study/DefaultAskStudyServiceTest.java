package com.asbg.awsstudymcp.study;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Source;
import com.asbg.awsstudymcp.qa.enums.Verification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DefaultAskStudyServiceTest {

	@Test
	void passesGeneratedQaToStorageWithInternalSourceAndReferenceMetadata() {
		var rag = mock(RagAnswerService.class);
		when(rag.generate("user", "질문")).thenReturn(new RagAnswerService.Answer("답변",
				new RagAnswerService.Classification(Domain.TECH, List.of("s3"), "s3"), List.of("ref"), List.of("ref", "ref2")));
		var saved = new AskStudyService.Response("saved", "답변", Domain.TECH, List.of("ref"),
				Verification.UNVERIFIED, 2);
		AskStudyPersistence persistence = (user, question, key, generate) -> {
			assertEquals("user", user);
			assertEquals("질문", question);
			assertEquals("retry-key", key);
			assertEquals(new AskStudyPersistence.GeneratedQa("답변", Domain.TECH, List.of("s3"), "s3",
					Source.INTERNAL_AI, Verification.UNVERIFIED, List.of("ref"), 2), generate.get());
			return saved;
		};

		assertSame(saved, service(rag, Map.of("persistence", persistence))
				.askStudy("user", new AskStudyService.Request(" 질문 ", "retry-key")));
	}

	@Test
	void savedRetryDoesNotCallRagAgain() {
		var rag = mock(RagAnswerService.class);
		var saved = new AskStudyService.Response("saved", "기존 답변", Domain.TECH, List.of(),
				Verification.UNVERIFIED, 0);
		AskStudyPersistence persistence = (user, question, key, generate) -> saved;

		assertSame(saved, service(rag, Map.of("persistence", persistence))
				.askStudy("user", new AskStudyService.Request("질문", "retry-key")));
		verifyNoInteractions(rag);
	}

	@Test
	void refusesRequestsWithoutStorageBeforeCallingRag() {
		var rag = mock(RagAnswerService.class);
		var error = assertThrows(ApiException.class,
				() -> service(rag, Map.of()).askStudy("user", new AskStudyService.Request("질문")));

		assertEquals(CommonErrorCode.INTERNAL_ERROR, error.code());
		verifyNoInteractions(rag);
	}

	private static DefaultAskStudyService service(RagAnswerService rag, Map<String, Object> beans) {
		return new DefaultAskStudyService(rag,
				new StaticListableBeanFactory(beans).getBeanProvider(AskStudyPersistence.class));
	}
}
