package com.asbg.awsstudymcp.search;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;

/**
 * 의미 검색 설정.
 * @param vectorBucket S3 Vectors 벡터 버킷
 * @param vectorIndex 벡터 인덱스. 임베딩 모델·차원과 짝이 맞아야 한다.
 * @param minSimilarity 이 값보다 유사도(1 - cosine 거리)가 낮은 결과는 버린다. 0이면 필터 없음
 */
@Validated
@ConfigurationProperties("app.search")
public record SearchProperties(
		@NotBlank @DefaultValue("clf-qa-vectors-dev") String vectorBucket,
		@NotBlank @DefaultValue("qa-index-gemini-v1") String vectorIndex,
		@DecimalMin("0.0") @DecimalMax("1.0") @DefaultValue("0") double minSimilarity) {
}
