package com.asbg.awsstudymcp.indexing;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.SQSBatchResponse;
import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import com.asbg.awsstudymcp.search.IndexingEvent;
import com.asbg.awsstudymcp.search.embedding.GeminiEmbeddingConfig;
import com.asbg.awsstudymcp.search.embedding.GeminiEmbeddingProperties;
import com.asbg.awsstudymcp.search.embedding.GeminiEmbeddingProvider;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.s3vectors.S3VectorsClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * 인덱싱 Lambda 진입점 (SQS 이벤트 소스, ReportBatchItemFailures 사용).
 * 실패한 메시지만 batchItemFailures로 돌려줘 SQS가 그것만 다시 전달하게 한다.
 * Spring 컨텍스트는 띄우지 않고 필요한 객체만 직접 만든다 (콜드 스타트 단축).
 *
 * <p>환경변수: docs/indexing.md 6-4
 */
public class IndexingHandler implements RequestHandler<SQSEvent, SQSBatchResponse> {

	private static final Logger log = LoggerFactory.getLogger(IndexingHandler.class);

	private final IndexingProcessor processor;
	private final JsonMapper mapper;

	/** Lambda 런타임이 쓰는 생성자. 콜드 스타트 때 한 번 만들고 호출 사이에 재사용한다. */
	public IndexingHandler() {
		this(fromEnv(System::getenv), JsonMapper.builder().build());
	}

	IndexingHandler(IndexingProcessor processor, JsonMapper mapper) {
		this.processor = processor;
		this.mapper = mapper;
	}

	@Override
	public SQSBatchResponse handleRequest(SQSEvent input, Context context) {
		List<SQSBatchResponse.BatchItemFailure> failures = new ArrayList<>();
		List<SQSEvent.SQSMessage> records = input.getRecords() == null ? List.of() : input.getRecords();
		for (SQSEvent.SQSMessage message : records) {
			try {
				processor.process(parse(message.getBody()), receiveCount(message));
			}
			catch (RuntimeException e) {
				// 본문에는 사용자 ID가 있어 messageId만 남긴다.
				log.atWarn().addKeyValue("messageId", message.getMessageId()).setCause(e).log("인덱싱 메시지 실패");
				failures.add(SQSBatchResponse.BatchItemFailure.builder()
					.withItemIdentifier(message.getMessageId())
					.build());
			}
		}
		return SQSBatchResponse.builder().withBatchItemFailures(failures).build();
	}

	// 모르는 schemaVersion·op는 기록할 대상이 불분명하므로 실패로 돌려 DLQ로 보낸다.
	IndexingEvent parse(String body) {
		IndexingEvent event;
		try {
			event = mapper.readValue(body, IndexingEvent.class);
		}
		catch (RuntimeException e) {
			throw new IndexingException("메시지 형식 오류", e);
		}
		if (event.schemaVersion() != IndexingEvent.SCHEMA_VERSION) {
			throw new IndexingException("지원하지 않는 schemaVersion: " + event.schemaVersion());
		}
		return event;
	}

	private static int receiveCount(SQSEvent.SQSMessage message) {
		Map<String, String> attributes = message.getAttributes();
		String value = attributes == null ? null : attributes.get("ApproximateReceiveCount");
		try {
			return value == null ? 1 : Integer.parseInt(value);
		}
		catch (NumberFormatException e) {
			return 1;
		}
	}

	static IndexingProcessor fromEnv(Function<String, String> env) {
		Region region = Region.of(required(env, "AWS_REGION"));
		DynamoDbClient dynamoDb = DynamoDbClient.builder().region(region).build();
		S3VectorsClient s3Vectors = S3VectorsClient.builder().region(region).build();
		var properties = new GeminiEmbeddingProperties(geminiApiKey(env, region),
				or(env, "GEMINI_EMBEDDING_MODEL", "gemini-embedding-2"),
				Integer.parseInt(or(env, "GEMINI_EMBEDDING_DIM", "768")),
				Duration.ofSeconds(Long.parseLong(or(env, "GEMINI_EMBEDDING_TIMEOUT_SECONDS", "10"))));
		var gemini = GeminiEmbeddingConfig.createClient(properties, com.google.genai.types.HttpOptions.builder());
		var embedding = new GeminiEmbeddingProvider(gemini.models::embedContent, properties.model(),
				properties.dimension());
		return new IndexingProcessor(new QaIndexStore(dynamoDb, required(env, "DYNAMODB_TABLE_NAME")),
				new S3VectorStore(s3Vectors, or(env, "S3_VECTORS_BUCKET", "clf-qa-vectors-dev"),
						or(env, "S3_VECTORS_INDEX", "qa-index-gemini-v1")),
				embedding, Clock.systemUTC());
	}

	// 키는 Secrets Manager에서 읽는다 (일반 문자열 시크릿). 로컬 실행용으로 GEMINI_API_KEY도 받는다.
	private static String geminiApiKey(Function<String, String> env, Region region) {
		String key = env.apply("GEMINI_API_KEY");
		if (key != null && !key.isBlank()) {
			return key;
		}
		String secretId = required(env, "GEMINI_SECRET_ID");
		try (SecretsManagerClient secrets = SecretsManagerClient.builder().region(region).build()) {
			return secrets.getSecretValue(r -> r.secretId(secretId)).secretString().strip();
		}
	}

	private static String required(Function<String, String> env, String name) {
		String value = env.apply(name);
		if (value == null || value.isBlank()) {
			throw new IllegalStateException("환경변수가 없습니다: " + name);
		}
		return value;
	}

	private static String or(Function<String, String> env, String name, String fallback) {
		String value = env.apply(name);
		return value == null || value.isBlank() ? fallback : value;
	}

}
