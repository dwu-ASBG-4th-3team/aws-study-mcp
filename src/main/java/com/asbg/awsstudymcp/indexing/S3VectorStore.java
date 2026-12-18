package com.asbg.awsstudymcp.indexing;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import software.amazon.awssdk.core.document.Document;
import software.amazon.awssdk.services.s3vectors.S3VectorsClient;
import software.amazon.awssdk.services.s3vectors.model.GetOutputVector;
import software.amazon.awssdk.services.s3vectors.model.ListOutputVector;
import software.amazon.awssdk.services.s3vectors.model.PutInputVector;
import software.amazon.awssdk.services.s3vectors.model.VectorData;

/** S3 Vectors 구현. 메타데이터 키는 docs/search-api.md 9절을 따른다. */
class S3VectorStore implements VectorStore {

	static final int QUESTION_PREVIEW_LENGTH = 200;

	private final S3VectorsClient client;
	private final String bucket;
	private final String index;

	S3VectorStore(S3VectorsClient client, String bucket, String index) {
		this.client = client;
		this.bucket = bucket;
		this.index = index;
	}

	@Override
	public Optional<List<Float>> find(String qaId) {
		List<GetOutputVector> vectors = client
			.getVectors(r -> r.vectorBucketName(bucket).indexName(index).keys(qaId).returnData(true))
			.vectors();
		return vectors.stream()
			.filter(v -> qaId.equals(v.key()) && v.data() != null && v.data().float32() != null)
			.findFirst()
			.map(v -> List.copyOf(v.data().float32()));
	}

	@Override
	public void put(String qaId, List<Float> vector, QaSnapshot qa) {
		PutInputVector input = PutInputVector.builder()
			.key(qaId)
			.data(VectorData.fromFloat32(vector))
			.metadata(metadata(qa))
			.build();
		client.putVectors(r -> r.vectorBucketName(bucket).indexName(index).vectors(input));
	}

	@Override
	public void delete(String qaId) {
		client.deleteVectors(r -> r.vectorBucketName(bucket).indexName(index).keys(qaId));
	}

	@Override
	public void forEach(Consumer<VectorInfo> consumer) {
		client.listVectorsPaginator(r -> r.vectorBucketName(bucket).indexName(index).returnMetadata(true))
			.vectors()
			.forEach(v -> consumer.accept(info(v)));
	}

	static VectorInfo info(ListOutputVector vector) {
		Map<String, Document> metadata = vector.metadata() == null || !vector.metadata().isMap() ? Map.of()
				: vector.metadata().asMap();
		Document userId = metadata.get("userId");
		Document qaVersion = metadata.get("qaVersion");
		return new VectorInfo(vector.key(), userId == null || !userId.isString() ? null : userId.asString(),
				qaVersion == null || !qaVersion.isNumber() ? null : qaVersion.asNumber().longValue());
	}

	static Document metadata(QaSnapshot qa) {
		Map<String, Document> map = new LinkedHashMap<>();
		map.put("userId", Document.fromString(qa.userId()));
		map.put("domain", Document.fromString(qa.domain().name()));
		if (qa.latestFeedback() != null) {
			map.put("latestFeedback", Document.fromString(qa.latestFeedback().name()));
		}
		map.put("verification", Document.fromString(qa.verification().name()));
		map.put("createdAt", Document.fromNumber(qa.createdAt().getEpochSecond()));
		map.put("questionPreview", Document.fromString(preview(qa.question())));
		map.put("qaVersion", Document.fromNumber(qa.version()));
		return Document.fromMap(map);
	}

	// 서로게이트 쌍이 잘리지 않도록 코드 포인트 기준으로 자른다.
	static String preview(String question) {
		if (question.codePointCount(0, question.length()) <= QUESTION_PREVIEW_LENGTH) {
			return question;
		}
		return question.substring(0, question.offsetByCodePoints(0, QUESTION_PREVIEW_LENGTH));
	}

}
