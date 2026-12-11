package com.asbg.awsstudymcp.search;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.document.Document;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3vectors.S3VectorsClient;
import software.amazon.awssdk.services.s3vectors.model.QueryOutputVector;
import software.amazon.awssdk.services.s3vectors.model.QueryVectorsResponse;
import software.amazon.awssdk.services.s3vectors.model.VectorData;

/**
 * S3 Vectors QueryVectors 호출. 인덱스는 cosine 거리라서 유사도는 1 - distance다.
 * 메타데이터 키는 docs/search-api.md 9절을 따른다.
 */
class S3VectorsSearchClient implements VectorSearchClient {

	private final S3VectorsClient client;
	private final String bucket;
	private final String index;

	S3VectorsSearchClient(S3VectorsClient client, String bucket, String index) {
		this.client = client;
		this.bucket = bucket;
		this.index = index;
	}

	@Override
	public List<VectorMatch> query(List<Float> vector, int topK, VectorFilter filter) {
		QueryVectorsResponse response;
		try {
			response = client.queryVectors(r -> r.vectorBucketName(bucket)
				.indexName(index)
				.topK(topK)
				.queryVector(VectorData.fromFloat32(vector))
				.filter(toFilter(filter))
				// 원문은 DynamoDB에서 다시 읽으므로 메타데이터는 받지 않는다.
				.returnMetadata(false)
				.returnDistance(true));
		}
		catch (SdkClientException e) {
			throw new VectorSearchException("S3 Vectors 연결 오류", true, e);
		}
		catch (AwsServiceException e) {
			// 오류 원문에 요청 정보가 들어갈 수 있어 상태와 오류 코드만 남긴다.
			String code = e.awsErrorDetails() == null ? "" : " " + e.awsErrorDetails().errorCode();
			throw new VectorSearchException("S3 Vectors 호출 실패: HTTP " + e.statusCode() + code, isRetryable(e), e);
		}
		List<VectorMatch> matches = new ArrayList<>();
		for (QueryOutputVector v : response.vectors()) {
			if (v.key() != null && v.distance() != null) {
				matches.add(new VectorMatch(v.key(), 1.0 - v.distance()));
			}
		}
		return matches;
	}

	// 호출 한도, 서버 오류는 잠시 뒤 다시 시도하면 성공할 수 있다. 권한·검증·인덱스 없음은 설정 문제다.
	static boolean isRetryable(AwsServiceException e) {
		return e.isThrottlingException() || e.statusCode() == 429 || e.statusCode() >= 500;
	}

	// {"$and": [{"userId": {"$eq": ..}}, ...]}. 조건이 하나면 $and 없이 보낸다.
	static Document toFilter(VectorFilter filter) {
		List<Document> conditions = new ArrayList<>();
		conditions.add(eq("userId", filter.userId()));
		if (filter.domain() != null) {
			conditions.add(eq("domain", filter.domain().name()));
		}
		if (filter.feedback() != null) {
			conditions.add(eq("latestFeedback", filter.feedback().name()));
		}
		if (conditions.size() == 1) {
			return conditions.getFirst();
		}
		return Document.fromMap(Map.of("$and", Document.fromList(conditions)));
	}

	private static Document eq(String key, String value) {
		return Document.fromMap(Map.of(key, Document.fromMap(Map.of("$eq", Document.fromString(value)))));
	}

}
