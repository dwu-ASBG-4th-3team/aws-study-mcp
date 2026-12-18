package com.asbg.awsstudymcp.analytics;

import java.time.Duration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.asbg.awsstudymcp.config.DynamoDbProperties;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.services.s3.S3Client;

@Configuration
class AnalyticsConfig {
	static final Duration TIMEOUT = Duration.ofSeconds(5);

	@Bean
	S3Client analyticsS3Client(DynamoDbProperties aws) {
		// 조회 서비스가 재시도 횟수와 남은 시간을 관리한다.
		return S3Client.builder().region(Region.of(aws.region()))
			.overrideConfiguration(c -> c.apiCallTimeout(TIMEOUT)
					.retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build()))
			.build();
	}
}
