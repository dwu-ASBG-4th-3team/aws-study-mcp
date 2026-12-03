package com.asbg.awsstudymcp.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Rating;
import com.asbg.awsstudymcp.search.VectorSearchClient.VectorFilter;
import com.asbg.awsstudymcp.search.VectorSearchClient.VectorMatch;
import com.asbg.awsstudymcp.search.VectorSearchClient.VectorSearchException;

import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3vectors.S3VectorsClient;
import software.amazon.awssdk.services.s3vectors.model.AccessDeniedException;
import software.amazon.awssdk.services.s3vectors.model.QueryOutputVector;
import software.amazon.awssdk.services.s3vectors.model.QueryVectorsRequest;
import software.amazon.awssdk.services.s3vectors.model.QueryVectorsResponse;
import software.amazon.awssdk.services.s3vectors.model.ServiceUnavailableException;
import software.amazon.awssdk.services.s3vectors.model.TooManyRequestsException;

class S3VectorsSearchClientTest {

	private QueryVectorsRequest sent;

	@Test
	void 요청에_버킷_인덱스_topK_필터를_넣고_유사도는_1_빼기_거리() {
		var client = client(request -> QueryVectorsResponse.builder()
			.vectors(QueryOutputVector.builder().key("qa-1").distance(0.1f).build(),
					QueryOutputVector.builder().key("qa-2").distance(0.35f).build())
			.build());

		List<VectorMatch> matches = client.query(List.of(0.5f, 0.5f), 6,
				new VectorFilter("user-1", Domain.TECH, Rating.CONFUSED));

		assertThat(sent.vectorBucketName()).isEqualTo("bucket");
		assertThat(sent.indexName()).isEqualTo("index");
		assertThat(sent.topK()).isEqualTo(6);
		assertThat(sent.queryVector().float32()).containsExactly(0.5f, 0.5f);
		assertThat(sent.returnDistance()).isTrue();
		assertThat(sent.returnMetadata()).isFalse();
		assertThat(sent.filter().toString()).isEqualTo(
				"{\"$and\": [{\"userId\": {\"$eq\": \"user-1\"}}, {\"domain\": {\"$eq\": \"TECH\"}}, {\"latestFeedback\": {\"$eq\": \"CONFUSED\"}}]}");
		assertThat(matches).extracting(VectorMatch::qaId).containsExactly("qa-1", "qa-2");
		assertThat(matches.get(0).similarity()).isCloseTo(0.9, org.assertj.core.data.Offset.offset(1e-6));
		assertThat(matches.get(1).similarity()).isCloseTo(0.65, org.assertj.core.data.Offset.offset(1e-6));
	}

	@Test
	void 조건이_userId뿐이면_and_없이_보낸다() {
		var client = client(request -> QueryVectorsResponse.builder().build());

		assertThat(client.query(List.of(1f), 5, new VectorFilter("user-1", null, null))).isEmpty();
		assertThat(sent.filter().toString()).isEqualTo("{\"userId\": {\"$eq\": \"user-1\"}}");
	}

	@Test
	void 호출_한도와_서버_오류와_네트워크_오류는_재시도_가능() {
		assertRetryable(TooManyRequestsException.builder().statusCode(429).build(), true);
		assertRetryable(ServiceUnavailableException.builder().statusCode(503).build(), true);
		assertRetryable(SdkClientException.create("connection reset"), true);
		assertRetryable(AccessDeniedException.builder()
			.statusCode(403)
			.awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDeniedException").errorMessage("secret detail").build())
			.build(), false);
	}

	private void assertRetryable(RuntimeException error, boolean retryable) {
		var client = client(request -> {
			throw error;
		});
		assertThatThrownBy(() -> client.query(List.of(1f), 5, new VectorFilter("user-1", null, null)))
			.isInstanceOfSatisfying(VectorSearchException.class, e -> {
				assertThat(e.isRetryable()).isEqualTo(retryable);
				assertThat(e.getMessage()).doesNotContain("secret detail");
			});
	}

	private S3VectorsSearchClient client(Function<QueryVectorsRequest, QueryVectorsResponse> handler) {
		S3VectorsClient sdk = new S3VectorsClient() {
			@Override
			public QueryVectorsResponse queryVectors(QueryVectorsRequest request) {
				sent = request;
				return handler.apply(request);
			}

			@Override
			public String serviceName() {
				return "s3vectors";
			}

			@Override
			public void close() {
			}
		};
		return new S3VectorsSearchClient(sdk, "bucket", "index");
	}

}
