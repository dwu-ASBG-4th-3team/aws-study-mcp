package com.asbg.awsstudymcp.search;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.asbg.awsstudymcp.config.DynamoDbProperties;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3vectors.S3VectorsClient;

@Configuration
@EnableConfigurationProperties(SearchProperties.class)
public class SearchConfig {

	// 자격 증명은 SDK 기본 체인(ECS 태스크 역할 등), 리전은 DynamoDB와 같은 값(AWS_REGION)을 쓴다.
	@Bean
	S3VectorsClient s3VectorsClient(DynamoDbProperties dynamoDb) {
		return S3VectorsClient.builder().region(Region.of(dynamoDb.region())).build();
	}

	@Bean
	VectorSearchClient vectorSearchClient(S3VectorsClient client, SearchProperties properties) {
		return new S3VectorsSearchClient(client, properties.vectorBucket(), properties.vectorIndex());
	}

}
