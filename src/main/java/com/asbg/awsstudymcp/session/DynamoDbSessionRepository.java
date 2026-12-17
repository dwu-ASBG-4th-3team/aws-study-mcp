package com.asbg.awsstudymcp.session;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Repository;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.common.Keys;
import com.asbg.awsstudymcp.common.Timestamps;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.enhanced.dynamodb.Expression;
import software.amazon.awssdk.enhanced.dynamodb.Key;
import software.amazon.awssdk.enhanced.dynamodb.model.PutItemEnhancedRequest;
import software.amazon.awssdk.enhanced.dynamodb.model.QueryConditional;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.TransactionConflictException;

@Repository
public class DynamoDbSessionRepository implements SessionRepository {

	private static final int MAX_ATTEMPTS = 5;
	private static final String SESSION_PREFIX = "SESSION#";

	private final DynamoDbClient client;
	private final DynamoDbTable<SessionItem> table;

	public DynamoDbSessionRepository(DynamoDbClient client, DynamoDbTable<SessionItem> table) {
		this.client = client;
		this.table = table;
	}

	@Override
	public void create(SessionItem session) {
		table.putItem(PutItemEnhancedRequest.builder(SessionItem.class)
			.item(session)
			.conditionExpression(Expression.builder()
				.expression("attribute_not_exists(#pk)")
				.putExpressionName("#pk", Keys.PK)
				.build())
			.build());
	}

	@Override
	public Optional<SessionItem> find(String userId, String sessionId) {
		Key key = key(userId, sessionId);
		return Optional.ofNullable(table.getItem(r -> r.key(key).consistentRead(true)));
	}

	// 1MB를 넘으면 SDK가 이어서 읽는다.
	@Override
	public List<SessionItem> findAll(String userId) {
		QueryConditional condition = QueryConditional.sortBeginsWith(
				Key.builder().partitionValue(Keys.userPk(userId)).sortValue(SESSION_PREFIX).build());
		return table.query(r -> r.queryConditional(condition).consistentRead(true)).items().stream().toList();
	}

	// MESSAGE 저장이 updatedAt으로 충돌을 판단하므로, 읽은 값이 그대로일 때만 더 큰 값을 쓴다.
	// 시계가 느린 서버가 이전 값으로 되돌리면 그 판단이 깨진다.
	@Override
	public Optional<SessionItem> rename(String userId, String sessionId, String title, Instant now) {
		for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
			Optional<SessionItem> found = find(userId, sessionId);
			if (found.isEmpty()) {
				return found;
			}
			SessionItem session = found.get();
			Instant updatedAt = now.truncatedTo(ChronoUnit.MILLIS);
			if (!updatedAt.isAfter(session.getUpdatedAt())) {
				updatedAt = session.getUpdatedAt().plusMillis(1);
			}
			try {
				update(session, title, updatedAt);
				session.setTitle(title);
				session.setUpdatedAt(updatedAt);
				return found;
			}
			catch (ConditionalCheckFailedException | TransactionConflictException e) {
				// 다시 읽는다. 삭제됐으면 빈 값을 돌려준다.
			}
		}
		throw new ApiException(CommonErrorCode.CONFLICT, "다른 요청이 같은 세션을 수정하고 있습니다. 다시 시도해 주세요.");
	}

	private void update(SessionItem session, String title, Instant updatedAt) {
		client.updateItem(r -> r.tableName(table.tableName())
			.key(Map.of(Keys.PK, AttributeValue.fromS(session.getPk()), Keys.SK, AttributeValue.fromS(session.getSk())))
			.updateExpression("SET #title = :title, #updatedAt = :updatedAt")
			.conditionExpression("attribute_exists(#pk) AND #updatedAt = :expected")
			.expressionAttributeNames(Map.of("#pk", Keys.PK, "#title", "title", "#updatedAt", "updatedAt"))
			.expressionAttributeValues(Map.of(
					":title", AttributeValue.fromS(title),
					":updatedAt", AttributeValue.fromS(Timestamps.format(updatedAt)),
					":expected", AttributeValue.fromS(Timestamps.format(session.getUpdatedAt())))));
	}

	@Override
	public boolean delete(String userId, String sessionId) {
		return table.deleteItem(key(userId, sessionId)) != null;
	}

	private static Key key(String userId, String sessionId) {
		return Key.builder().partitionValue(Keys.userPk(userId)).sortValue(Keys.sessionSk(sessionId)).build();
	}

}
