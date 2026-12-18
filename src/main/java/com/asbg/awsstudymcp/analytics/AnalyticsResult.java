package com.asbg.awsstudymcp.analytics;

import java.math.BigDecimal;
import java.util.List;

import com.asbg.awsstudymcp.qa.enums.Domain;

public record AnalyticsResult(String userId, String snapshotAt, String analyzedAt, int totalQuestions,
		int recentQuestions, List<DomainStat> domainStats, List<WeakTopic> weakTopics,
		List<ReviewItem> nextReviewItems, List<RepeatedTopic> repeatedTopics) {

	public enum Priority { HIGH, MEDIUM, LOW, INSUFFICIENT_DATA }
	public enum Reason { CONFUSED, WEAK_TOPIC }

	public record DomainStat(Domain domain, int questionCount, BigDecimal questionRatio, int ratedCount,
			int understoodCount, int confusedCount, int wrongCount, BigDecimal understoodRate,
			BigDecimal confusionRate, BigDecimal wrongRate, BigDecimal feedbackRate, int taggedQuestionCount,
			int repeatCount, BigDecimal repeatRate, int recentQuestionCount, BigDecimal recentQuestionRatio,
			BigDecimal reviewScore, Priority reviewPriority) {

		static DomainStat empty(Domain domain) {
			return new DomainStat(domain, 0, null, 0, 0, 0, 0, null, BigDecimal.ZERO, null, null,
					0, 0, null, 0, null, null, Priority.INSUFFICIENT_DATA);
		}
	}

	public record WeakTopic(Domain domain, String primaryTag, int questionCount, int confusedCount,
			BigDecimal confusionRate, int repeatCount) {}

	public record ReviewItem(String qaId, String question, Domain domain, String primaryTag, Reason reason) {}

	public record RepeatedTopic(Domain domain, String primaryTag, int questionCount, int repeatCount,
			String lastQuestionAt) {}
}
