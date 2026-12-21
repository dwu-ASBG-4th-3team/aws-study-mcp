package com.asbg.awsstudymcp.message;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Repository;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.common.Keys;
import com.asbg.awsstudymcp.common.Timestamps;
import com.asbg.awsstudymcp.session.SessionItem;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.enhanced.dynamodb.Key;
import software.amazon.awssdk.enhanced.dynamodb.model.QueryConditional;
import software.amazon.awssdk.enhanced.dynamodb.model.QueryEnhancedRequest;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.DeleteRequest;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.Update;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;

@Repository
public class DynamoDbMessageRepository implements MessageRepository {

	// BatchWriteItem 한 번의 최대 개수
	private static final int BATCH_SIZE = 25;
	private static final int MAX_BATCH_ATTEMPTS = 5;
	private static final long BATCH_BACKOFF_MILLIS = 50;
	private static final Set<String> RETRYABLE_REASONS = Set.of("None", "ConditionalCheckFailed",
			"TransactionConflict");

	private final DynamoDbClient client;
	private final DynamoDbTable<MessageItem> table;

	public DynamoDbMessageRepository(DynamoDbClient client, DynamoDbTable<MessageItem> table) {
		this.client = client;
		this.table = table;
	}

	@Override
	public List<MessageItem> findNewest(String userId, String sessionId, String beforeMessageId, int limit) {
		QueryEnhancedRequest.Builder request = query(userId, sessionId, beforeMessageId).scanIndexForward(false)
			.limit(limit);
		// 한 번의 Query는 1MB까지만 읽으므로 모자라면 SDK가 이어서 읽는다.
		return table.query(request.build()).items().stream().limit(limit).toList();
	}

	@Override
	public List<MessageItem> findAllAfter(String userId, String sessionId, String afterMessageId) {
		return table.query(query(userId, sessionId, afterMessageId).build()).items().stream().toList();
	}

	// SK가 MSG#{sessionId}#{ULID}라서 prefix 안에서 startMessageId 다음 위치부터 조회 방향대로 읽는다.
	private static QueryEnhancedRequest.Builder query(String userId, String sessionId, String startMessageId) {
		QueryEnhancedRequest.Builder request = QueryEnhancedRequest.builder()
			.queryConditional(QueryConditional.sortBeginsWith(Key.builder()
				.partitionValue(Keys.userPk(userId))
				.sortValue(Keys.msgPrefix(sessionId))
				.build()))
			.consistentRead(true);
		if (startMessageId != null) {
			request.exclusiveStartKey(primaryKey(Keys.userPk(userId), Keys.msgSk(sessionId, startMessageId)));
		}
		return request;
	}

	@Override
	public boolean save(MessageItem message, SessionItem readSession, Instant newUpdatedAt, String newTitle) {
		return save(message, readSession, newUpdatedAt, newTitle, null);
	}

	@Override
	public boolean save(MessageItem message, SessionItem readSession, Instant newUpdatedAt, String newTitle,
			String requestId) {
		Map<String, String> names = new HashMap<>(Map.of("#pk", Keys.PK, "#updatedAt", "updatedAt"));
		Map<String, AttributeValue> values = new HashMap<>();
		values.put(":updatedAt", AttributeValue.fromS(Timestamps.format(newUpdatedAt)));
		values.put(":expected", AttributeValue.fromS(Timestamps.format(readSession.getUpdatedAt())));
		String expression = "SET #updatedAt = :updatedAt";
		if (newTitle != null) {
			names.put("#title", "title");
			values.put(":title", AttributeValue.fromS(newTitle));
			expression += ", #title = :title";
		}
		Update sessionUpdate = Update.builder()
			.tableName(table.tableName())
			.key(primaryKey(readSession.getPk(), readSession.getSk()))
			.updateExpression(expression)
			.conditionExpression("attribute_exists(#pk) AND #updatedAt = :expected")
			.expressionAttributeNames(names)
			.expressionAttributeValues(values)
			.build();
		Put messagePut = Put.builder()
			.tableName(table.tableName())
			.item(table.tableSchema().itemToMap(message, true))
			.conditionExpression("attribute_not_exists(#pk)")
			.expressionAttributeNames(Map.of("#pk", Keys.PK))
			.build();
		var writes = new ArrayList<>(List.of(
				TransactWriteItem.builder().update(sessionUpdate).build(),
				TransactWriteItem.builder().put(messagePut).build()));
		if (requestId != null) {
			writes.add(TransactWriteItem.builder()
					.put(answerMarker(message.getUserId(), message.getSessionId(), requestId, false)).build());
		}
		try {
			client.transactWriteItems(r -> r.transactItems(writes));
			return true;
		}
		catch (TransactionCanceledException e) {
			List<String> reasons = e.cancellationReasons().stream().map(CancellationReason::code).toList();
			if (requestId != null && reasons.size() == 3 && "ConditionalCheckFailed".equals(reasons.get(2))) {
				throw new ApiException(CommonErrorCode.CONFLICT, "이미 중지됐거나 저장된 답변 요청입니다.");
			}
			if (!RETRYABLE_REASONS.containsAll(reasons) || reasons.stream().allMatch("None"::equals)) {
				throw e;
			}
			return false;
		}
	}

	@Override
	public boolean hasAnswerOutcome(String userId, String sessionId, String requestId) {
		return client.getItem(r -> r.tableName(table.tableName()).consistentRead(true)
				.key(primaryKey(Keys.userPk(userId), Keys.webAnswerSk(sessionId, requestId)))).hasItem();
	}

	@Override
	public boolean cancelAnswer(String userId, String sessionId, String requestId) {
		Put marker = answerMarker(userId, sessionId, requestId, true);
		try {
			client.putItem(r -> r.tableName(marker.tableName()).item(marker.item())
					.conditionExpression(marker.conditionExpression()).expressionAttributeNames(marker.expressionAttributeNames())
					.expressionAttributeValues(marker.expressionAttributeValues()));
			return true;
		} catch (ConditionalCheckFailedException e) {
			return false;
		}
	}

	// The cancellation and MESSAGE transaction contend on the same key across server instances.
	private Put answerMarker(String userId, String sessionId, String requestId, boolean cancelled) {
		var item = new HashMap<>(primaryKey(Keys.userPk(userId), Keys.webAnswerSk(sessionId, requestId)));
		item.put("cancelled", AttributeValue.fromBool(cancelled));
		item.put("expiresAt", AttributeValue.fromN(Long.toString(Instant.now().plusSeconds(86_400).getEpochSecond())));
		var put = Put.builder().tableName(table.tableName()).item(item);
		if (cancelled) {
			return put.conditionExpression("attribute_not_exists(#pk) OR #cancelled = :yes")
					.expressionAttributeNames(Map.of("#pk", Keys.PK, "#cancelled", "cancelled"))
					.expressionAttributeValues(Map.of(":yes", AttributeValue.fromBool(true))).build();
		}
		return put.conditionExpression("attribute_not_exists(#pk)")
				.expressionAttributeNames(Map.of("#pk", Keys.PK)).build();
	}

	@Override
	public int deleteAll(String userId, String sessionId) {
		List<WriteRequest> deletes = client
			.queryPaginator(r -> r.tableName(table.tableName())
				.keyConditionExpression("#pk = :pk AND begins_with(#sk, :prefix)")
				.projectionExpression("#pk, #sk")
				.expressionAttributeNames(Map.of("#pk", Keys.PK, "#sk", Keys.SK))
				.expressionAttributeValues(Map.of(
						":pk", AttributeValue.fromS(Keys.userPk(userId)),
						":prefix", AttributeValue.fromS(Keys.msgPrefix(sessionId))))
				.consistentRead(true))
			.items()
			.stream()
			.map(key -> WriteRequest.builder().deleteRequest(DeleteRequest.builder().key(key).build()).build())
			.toList();
		for (int from = 0; from < deletes.size(); from += BATCH_SIZE) {
			deleteBatch(deletes.subList(from, Math.min(from + BATCH_SIZE, deletes.size())));
		}
		return deletes.size();
	}

	// 처리하지 못한 항목은 간격을 두 배씩 늘려 다시 보낸다.
	private void deleteBatch(List<WriteRequest> batch) {
		Map<String, List<WriteRequest>> pending = Map.of(table.tableName(), batch);
		for (int attempt = 0; attempt < MAX_BATCH_ATTEMPTS; attempt++) {
			if (attempt > 0) {
				pause(BATCH_BACKOFF_MILLIS << (attempt - 1));
			}
			Map<String, List<WriteRequest>> requested = pending;
			pending = client.batchWriteItem(r -> r.requestItems(requested)).unprocessedItems();
			if (pending.isEmpty()) {
				return;
			}
		}
		throw new IllegalStateException("MESSAGE 일괄 삭제를 끝내지 못했습니다.");
	}

	private static void pause(long millis) {
		try {
			Thread.sleep(millis);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("MESSAGE 일괄 삭제가 중단되었습니다.", e);
		}
	}

	private static Map<String, AttributeValue> primaryKey(String pk, String sk) {
		return Map.of(Keys.PK, AttributeValue.fromS(pk), Keys.SK, AttributeValue.fromS(sk));
	}

}
