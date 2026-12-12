package com.asbg.awsstudymcp.qa;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Rating;
import com.asbg.awsstudymcp.search.IndexingPublisher;
import com.asbg.awsstudymcp.support.LocalDynamoDb;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient;
import software.amazon.awssdk.enhanced.dynamodb.TableSchema;

class QaIndexingTest {

	private static DynamoDbQaRepository repository;

	private final IndexingPublisher publisher = mock(IndexingPublisher.class);
	private final QaService service = new QaService(repository, publisher);
	private final String user = Ulid.next();

	@BeforeAll
	static void startDynamoDb() {
		var dynamoDb = LocalDynamoDb.client();
		var enhanced = DynamoDbEnhancedClient.builder().dynamoDbClient(dynamoDb).build();
		var table = enhanced.table("qa-indexing-test", TableSchema.fromBean(QaItem.class));
		LocalDynamoDb.createTable(table);
		repository = new DynamoDbQaRepository(enhanced, dynamoDb, table);
	}

	@Test
	void newSavePublishesUpsertAfterWrite() {
		// 발행 시점에는 이미 저장돼 있어야 한다.
		doAnswer(invocation -> {
			assertThat(repository.find(user, invocation.getArgument(1))).isPresent();
			return null;
		}).when(publisher).upsert(anyString(), anyString());

		var saved = service.save(user, "q", "a", Domain.TECH, null);

		verify(publisher).upsert(user, saved.qaId());
		verifyNoMoreInteractions(publisher);
	}

	@Test
	void idempotentReplayPublishesOnce() {
		var first = service.save(user, "q", "a", Domain.TECH, null, "key-1");
		service.save(user, "q", "a", Domain.TECH, null, "key-1");

		verify(publisher).upsert(user, first.qaId());
		verifyNoMoreInteractions(publisher);
	}

	@Test
	void conflictAndDeletedReplayDoNotPublish() {
		var first = service.save(user, "q", "a", Domain.TECH, null, "key-1");
		clearInvocations(publisher);

		assertThatThrownBy(() -> service.save(user, "x", "a", Domain.TECH, null, "key-1"))
			.isInstanceOf(ApiException.class);
		verifyNoInteractions(publisher);

		service.delete(user, first.qaId());
		clearInvocations(publisher);
		assertThatThrownBy(() -> service.save(user, "q", "a", Domain.TECH, null, "key-1"))
			.isInstanceOf(ApiException.class);
		verifyNoInteractions(publisher);
	}

	@Test
	void invalidOrFailedSaveDoesNotPublish() {
		assertThatThrownBy(() -> service.save(user, " ", "a", Domain.TECH, null)).isInstanceOf(ApiException.class);
		assertThatThrownBy(() -> service.save(user, "q", "a", Domain.TECH, null, "a b"))
			.isInstanceOf(ApiException.class);

		QaRepository failing = mock(QaRepository.class);
		when(failing.saveIfKeyUnused(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.any()))
			.thenThrow(new IllegalStateException("write failed"));
		assertThatThrownBy(() -> new QaService(failing, publisher).save(user, "q", "a", Domain.TECH, null, "key-1"))
			.isInstanceOf(IllegalStateException.class);

		verifyNoInteractions(publisher);
	}

	@Test
	void ratePublishesUpdateMeta() {
		var saved = service.save(user, "q", "a", Domain.TECH, null);
		clearInvocations(publisher);

		service.rate(user, saved.qaId(), Rating.CONFUSED);

		verify(publisher).updateMeta(user, saved.qaId());
		verifyNoMoreInteractions(publisher);
	}

	@Test
	void ratingMissingRecordDoesNotPublish() {
		assertThatThrownBy(() -> service.rate(user, Ulid.next(), Rating.CONFUSED)).isInstanceOf(ApiException.class);

		verifyNoInteractions(publisher);
	}

	@Test
	void deletePublishesOnlyWhenDeleted() {
		var saved = service.save(user, "q", "a", Domain.TECH, null);
		clearInvocations(publisher);

		service.delete(user, saved.qaId());
		assertThatThrownBy(() -> service.delete(user, saved.qaId())).isInstanceOf(ApiException.class);

		verify(publisher).delete(user, saved.qaId());
		verifyNoMoreInteractions(publisher);
	}

}
