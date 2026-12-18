package com.asbg.awsstudymcp.analytics;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Objects;

import org.springframework.stereotype.Component;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.qa.enums.Domain;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

@Component
class AnalyticsParser {
	private final ObjectReader reader;

	AnalyticsParser(JsonMapper mapper) {
		// 앱 전역 설정은 유지하고 S3 계약에만 엄격한 역직렬화를 적용한다.
		reader = mapper.rebuild()
			.enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
			.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
					DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
					DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
			.withCoercionConfig(LogicalType.Enum, c -> c.setCoercion(CoercionInputShape.Integer, CoercionAction.Fail))
			.disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
			.withCoercionConfig(LogicalType.Textual, c -> c
					.setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
					.setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
					.setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
			.withCoercionConfigDefaults(c -> c.setCoercion(CoercionInputShape.String, CoercionAction.Fail)
					.setCoercion(CoercionInputShape.EmptyString, CoercionAction.Fail))
			.build().readerFor(AnalyticsResult.class);
	}

	AnalyticsResult parse(byte[] json, String userId) {
		try {
			AnalyticsResult data = reader.readValue(json);
			if (!userId.equals(data.userId()) || utc(data.snapshotAt()).isAfter(utc(data.analyzedAt()))) {
				throw new IllegalArgumentException();
			}
			for (var stat : data.domainStats()) {
				Objects.requireNonNull(stat.domain());
				Objects.requireNonNull(stat.confusionRate());
				if (stat.domain() == Domain.UNCLASSIFIED && stat.reviewPriority() != null) {
					throw new IllegalArgumentException();
				}
			}
			for (var topic : data.weakTopics()) {
				Objects.requireNonNull(topic.domain());
				Objects.requireNonNull(topic.primaryTag());
				Objects.requireNonNull(topic.confusionRate());
			}
			for (var item : data.nextReviewItems()) {
				Objects.requireNonNull(item.qaId());
				Objects.requireNonNull(item.question());
				Objects.requireNonNull(item.domain());
				Objects.requireNonNull(item.reason());
			}
			for (var topic : data.repeatedTopics()) {
				Objects.requireNonNull(topic.domain());
				Objects.requireNonNull(topic.primaryTag());
				utc(topic.lastQuestionAt());
			}
			return data;
		}
		catch (RuntimeException invalid) {
			// Jackson 예외에는 본문 일부가 포함될 수 있어 전달하지 않는다.
			throw new ApiException(AnalyticsErrorCode.INVALID);
		}
	}

	private static OffsetDateTime utc(String value) {
		var date = OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME);
		if (!ZoneOffset.UTC.equals(date.getOffset())) {
			throw new IllegalArgumentException();
		}
		return date;
	}
}
