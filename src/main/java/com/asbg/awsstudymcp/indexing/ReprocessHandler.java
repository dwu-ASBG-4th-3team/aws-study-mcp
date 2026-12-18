package com.asbg.awsstudymcp.indexing;

import java.time.Clock;
import java.util.Map;
import java.util.function.Function;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.s3vectors.S3VectorsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * 재처리 Lambda 진입점. EventBridge Scheduler가 입력 {"mode": "..."}로 호출한다.
 * <ul>
 * <li>{@code REPUBLISH}: 30분마다 (기본값)</li>
 * <li>{@code VERIFY_VECTORS}: 하루 1회</li>
 * </ul>
 * 환경변수: docs/indexing-lambda.md 5절
 */
public class ReprocessHandler implements RequestHandler<Map<String, Object>, String> {

	private final Reprocessor reprocessor;

	public ReprocessHandler() {
		this(fromEnv(System::getenv));
	}

	ReprocessHandler(Reprocessor reprocessor) {
		this.reprocessor = reprocessor;
	}

	@Override
	public String handleRequest(Map<String, Object> input, Context context) {
		Object mode = input == null ? null : input.get("mode");
		if (mode == null || "REPUBLISH".equals(mode)) {
			return reprocessor.republish().toString();
		}
		if ("VERIFY_VECTORS".equals(mode)) {
			return reprocessor.verifyVectors().toString();
		}
		throw new IllegalArgumentException("알 수 없는 mode: " + mode);
	}

	static Reprocessor fromEnv(Function<String, String> env) {
		Region region = Region.of(IndexingHandler.required(env, "AWS_REGION"));
		return new Reprocessor(
				new QaIndexStore(DynamoDbClient.builder().region(region).build(),
						IndexingHandler.required(env, "DYNAMODB_TABLE_NAME")),
				new S3VectorStore(S3VectorsClient.builder().region(region).build(),
						IndexingHandler.or(env, "S3_VECTORS_BUCKET", "clf-qa-vectors-dev"),
						IndexingHandler.or(env, "S3_VECTORS_INDEX", "qa-index-gemini-v1")),
				new SqsIndexingQueue(SqsClient.builder().region(region).build(),
						IndexingHandler.required(env, "INDEXING_QUEUE_URL"), JsonMapper.builder().build()),
				IndexingHandler.or(env, "GEMINI_EMBEDDING_MODEL", "gemini-embedding-2"), Clock.systemUTC());
	}

}
