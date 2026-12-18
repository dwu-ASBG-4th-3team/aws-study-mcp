package com.asbg.awsstudymcp.idempotency;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import com.asbg.awsstudymcp.common.Keys;

import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbAttribute;
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbBean;
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbPartitionKey;
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbSortKey;

// ERD 상세 명세서 3.6 IDEMPOTENCY. qaId와 qaIds 중 하나만 저장한다. ask_study가 처리 중인 키에는 둘 다 없다.
@DynamoDbBean
public class IdempotencyItem {

	public static final Duration TTL = Duration.ofHours(24);

	private String pk;
	private String sk;
	private String userId;
	private String key;
	private String qaId;
	private List<String> qaIds;
	// 기록으로 저장 전용. 이 키를 처음 사용한 출처 세션
	private String sessionId;
	// 아래 세 속성은 ask_study만 쓴다.
	private String questionHash;
	private String ownerToken;
	private List<String> sources;
	// TTL 속성. Number(epoch seconds)
	private Long expiresAt;

	// Enhanced Client가 사용한다. 새 항목은 forSingle(), forBatch()로 만든다.
	public IdempotencyItem() {
	}

	// MCP 단건 저장
	public static IdempotencyItem forSingle(String userId, String key, String qaId, Instant createdAt) {
		if (qaId == null || qaId.isBlank()) {
			throw new IllegalArgumentException("qaId is required");
		}
		IdempotencyItem item = base(userId, key, createdAt);
		item.qaId = qaId;
		return item;
	}

	// 웹 "기록으로 저장". 생성된 QA가 한 건이어도 qaIds를 쓴다.
	public static IdempotencyItem forBatch(String userId, String key, List<String> qaIds, Instant createdAt) {
		if (qaIds == null || qaIds.isEmpty()) {
			throw new IllegalArgumentException("qaIds is required");
		}
		IdempotencyItem item = base(userId, key, createdAt);
		item.qaIds = List.copyOf(qaIds);
		return item;
	}

	// QA가 모두 삭제된 뒤에도 다른 세션의 재사용을 구분할 수 있게 출처 세션을 함께 저장한다.
	public static IdempotencyItem forBatch(String userId, String key, List<String> qaIds, String sessionId,
			Instant createdAt) {
		IdempotencyItem item = forBatch(userId, key, qaIds, createdAt);
		item.sessionId = sessionId;
		return item;
	}

	// ask_study의 선점. 서버가 중간에 멈춰도 다시 시도할 수 있게 lease만큼만 유효하다.
	public static IdempotencyItem forAskClaim(String userId, String key, String questionHash, String ownerToken,
			Instant createdAt, Duration lease) {
		IdempotencyItem item = base(userId, key, createdAt);
		item.questionHash = questionHash;
		item.ownerToken = ownerToken;
		item.expiresAt = createdAt.plus(lease).getEpochSecond();
		return item;
	}

	// ask_study의 완료 결과. 재시도 응답에 필요한 sources를 함께 저장한다.
	public static IdempotencyItem forAskResult(String userId, String key, String questionHash, String qaId,
			List<String> sources, Instant createdAt) {
		IdempotencyItem item = forSingle(userId, key, qaId, createdAt);
		item.questionHash = questionHash;
		item.sources = List.copyOf(sources);
		return item;
	}

	private static IdempotencyItem base(String userId, String key, Instant createdAt) {
		IdempotencyItem item = new IdempotencyItem();
		item.pk = Keys.userPk(userId);
		item.sk = Keys.idempotencySk(key);
		item.userId = userId;
		item.key = key;
		item.expiresAt = createdAt.plus(TTL).getEpochSecond();
		return item;
	}

	@DynamoDbPartitionKey
	@DynamoDbAttribute(Keys.PK)
	public String getPk() {
		return pk;
	}

	public void setPk(String pk) {
		this.pk = pk;
	}

	@DynamoDbSortKey
	@DynamoDbAttribute(Keys.SK)
	public String getSk() {
		return sk;
	}

	public void setSk(String sk) {
		this.sk = sk;
	}

	public String getUserId() {
		return userId;
	}

	public void setUserId(String userId) {
		this.userId = userId;
	}

	public String getKey() {
		return key;
	}

	public void setKey(String key) {
		this.key = key;
	}

	public String getQaId() {
		return qaId;
	}

	public void setQaId(String qaId) {
		this.qaId = qaId;
	}

	public List<String> getQaIds() {
		return qaIds;
	}

	public void setQaIds(List<String> qaIds) {
		this.qaIds = qaIds;
	}

	public String getSessionId() {
		return sessionId;
	}

	public void setSessionId(String sessionId) {
		this.sessionId = sessionId;
	}

	public String getQuestionHash() {
		return questionHash;
	}

	public void setQuestionHash(String questionHash) {
		this.questionHash = questionHash;
	}

	public String getOwnerToken() {
		return ownerToken;
	}

	public void setOwnerToken(String ownerToken) {
		this.ownerToken = ownerToken;
	}

	public List<String> getSources() {
		return sources;
	}

	public void setSources(List<String> sources) {
		this.sources = sources;
	}

	public Long getExpiresAt() {
		return expiresAt;
	}

	public void setExpiresAt(Long expiresAt) {
		this.expiresAt = expiresAt;
	}

}
