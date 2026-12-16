package com.asbg.awsstudymcp.search;

import java.time.Clock;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.asbg.awsstudymcp.config.DynamoDbProperties;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import tools.jackson.databind.json.JsonMapper;

/** INDEXING_QUEUE_URL이 있을 때만 SQS 클라이언트를 만든다. 큐가 없는 로컬·CI에서도 서버는 뜬다. */
@Configuration
@EnableConfigurationProperties(IndexingProperties.class)
public class IndexingConfig {

	private static final Logger log = LoggerFactory.getLogger(IndexingConfig.class);

	// 발행은 사용자 요청 안에서 하므로 재시도를 포함한 전체 시간을 제한한다.
	static final Duration CALL_TIMEOUT = Duration.ofSeconds(2);

	// SqsIndexingPublisher의 close()는 Spring이 종료 시 자동으로 호출한다.
	@Bean
	IndexingPublisher indexingPublisher(IndexingProperties properties, DynamoDbProperties aws, JsonMapper mapper) {
		String queueUrl = properties.queueUrl();
		if (queueUrl == null || queueUrl.isBlank()) {
			log.warn("INDEXING_QUEUE_URL이 없어 인덱싱 이벤트 발행이 꺼져 있습니다.");
			return new LoggingIndexingPublisher();
		}
		return new SqsIndexingPublisher(createClient(aws.region()), queueUrl, mapper, Clock.systemUTC());
	}

	// 자격 증명은 SDK 기본 체인(ECS 태스크 역할, 로컬 프로필 등)을 사용한다.
	static SqsClient createClient(String region) {
		return SqsClient.builder()
			.region(Region.of(region))
			.overrideConfiguration(c -> c.apiCallTimeout(CALL_TIMEOUT))
			.build();
	}

}
