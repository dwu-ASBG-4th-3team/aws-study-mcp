package com.asbg.awsstudymcp.study;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.message.MessageItem;
import com.asbg.awsstudymcp.message.MessageService;
import com.asbg.awsstudymcp.qa.enums.Domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class WebStudyServiceTest {

	private final MessageService messages = mock(MessageService.class);
	private final RagAnswerService rag = mock(RagAnswerService.class);
	private final WebStudyService service = new WebStudyService(messages, rag);

	@Test
	void savesMessageWithAllContextQaIdsEvenWhenOnlyOneWasCited() {
		var previous = message("before", "이전 질문", "이전 답변");
		when(messages.findRecent("user", "session")).thenReturn(List.of(previous));
		var context = List.of(new RagAnswerService.ConversationTurn("이전 질문", "이전 답변"));
		when(rag.generate("user", "질문", context)).thenReturn(new RagAnswerService.Answer("답변",
				new RagAnswerService.Classification(Domain.TECH, List.of("s3"), "s3"),
				List.of("qa1"), List.of("qa1", "qa2")));
		var saved = message("saved", "질문", "답변");
		saved.setReferenceCount(2);
		when(messages.save("user", "session", "질문", "답변", List.of("qa1", "qa2"))).thenReturn(saved);

		var response = service.answer("user", "session", " 질문 ");

		assertEquals("saved", response.messageId());
		assertEquals(2, response.referenceCount());
	}

	@Test
	void doesNotSaveWhenAnswerGenerationFails() {
		when(messages.findRecent("user", "session")).thenReturn(List.of());
		var failure = new ApiException(CommonErrorCode.RATE_LIMITED);
		when(rag.generate("user", "질문", List.of())).thenThrow(failure);

		assertSame(failure, assertThrows(ApiException.class, () -> service.answer("user", "session", "질문")));
		verify(messages).findRecent("user", "session");
		verifyNoMoreInteractions(messages);
	}

	@Test
	void doesNotGenerateWhenSessionLookupFails() {
		when(messages.findRecent("user", "session")).thenThrow(new ApiException(CommonErrorCode.FORBIDDEN));

		assertThrows(ApiException.class, () -> service.answer("user", "session", "질문"));
		verifyNoInteractions(rag);
	}

	@Test
	void doesNotSaveWhenServerThreadIsInterruptedBeforeStorage() {
		when(messages.findRecent("user", "session")).thenReturn(List.of());
		when(rag.generate("user", "질문", List.of())).thenAnswer(call -> {
			Thread.currentThread().interrupt();
			return new RagAnswerService.Answer("답변",
					new RagAnswerService.Classification(Domain.TECH, List.of("s3"), "s3"),
					List.of(), List.of());
		});

		try {
			var error = assertThrows(ApiException.class, () -> service.answer("user", "session", "질문"));
			assertEquals(CommonErrorCode.CONFLICT, error.code());
			verify(messages).findRecent("user", "session");
			verifyNoMoreInteractions(messages);
		} finally {
			Thread.interrupted();
		}
	}

	private static MessageItem message(String messageId, String question, String answer) {
		var item = MessageItem.create("user", "session", messageId, Instant.parse("2026-12-03T01:00:00Z"));
		item.setQuestion(question);
		item.setAnswer(answer);
		return item;
	}
}
