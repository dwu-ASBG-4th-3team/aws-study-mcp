package com.asbg.awsstudymcp.analytics;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.function.BiFunction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.asbg.awsstudymcp.analytics.AnalyticsResult.DomainStat;
import com.asbg.awsstudymcp.analytics.AnalyticsResult.RepeatedTopic;
import com.asbg.awsstudymcp.analytics.AnalyticsResult.ReviewItem;
import com.asbg.awsstudymcp.analytics.AnalyticsResult.WeakTopic;
import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.BaseResponse;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.qa.enums.Domain;

@RestController
@RequestMapping("/api/analytics")
public class AnalyticsController implements AnalyticsControllerDoc {
	private static final Logger log = LoggerFactory.getLogger(AnalyticsController.class);
	private final AnalyticsService service;

	AnalyticsController(AnalyticsService service) {
		this.service = service;
	}

	public record Summary(boolean analysisAvailable, String analyzedAt, Integer totalQuestions, Integer recentQuestions,
			List<DomainStat> domainStats, List<WeakTopic> weakTopics, List<ReviewItem> nextReviewItems) {
		static Summary from(AnalyticsResult data) {
			if (data == null) {
				return new Summary(false, null, null, null, List.of(), List.of(), List.of());
			}
			if (data.totalQuestions() == 0) {
				var domains = List.of(Domain.CONCEPTS, Domain.SECURITY, Domain.TECH, Domain.BILLING);
				return new Summary(true, data.analyzedAt(), 0, 0, domains.stream().map(DomainStat::empty).toList(),
						List.of(), List.of());
			}
			return new Summary(true, data.analyzedAt(), data.totalQuestions(), data.recentQuestions(),
					data.domainStats(), data.weakTopics().stream().limit(5).toList(),
					data.nextReviewItems().stream().limit(5).toList());
		}
	}

	public record Repeated(boolean analysisAvailable, String analyzedAt, Domain domain, Long taggedQuestionCount,
			Long totalRepeatCount, BigDecimal repeatRate, List<RepeatedTopic> repeatedTopics) {
		static Repeated from(AnalyticsResult data, Domain domain) {
			if (data == null) {
				return new Repeated(false, null, domain, null, null, null, List.of());
			}
			long tagged = 0;
			long repeats = 0;
			for (var stat : data.domainStats()) {
				if (domain == null || stat.domain() == domain) {
					tagged += stat.taggedQuestionCount();
					repeats += stat.repeatCount();
				}
			}
			var topics = data.repeatedTopics().stream()
				.filter(topic -> domain == null || topic.domain() == domain).toList();
			var rate = tagged == 0 ? null : BigDecimal.valueOf(repeats).movePointRight(2)
				.divide(BigDecimal.valueOf(tagged), 2, RoundingMode.HALF_UP);
			return new Repeated(true, data.analyzedAt(), domain, tagged, repeats, rate, topics);
		}
	}

	@GetMapping("/summary")
	public BaseResponse<Summary> summary() {
		return respond("REST-006", null, (data, domain) -> Summary.from(data));
	}

	@GetMapping("/repeated-questions")
	public BaseResponse<Repeated> repeated(@RequestParam(required = false) String domain) {
		return respond("REST-007", domain, Repeated::from);
	}

	private <T> BaseResponse<T> respond(String api, String filter,
			BiFunction<AnalyticsResult, Domain, T> project) {
		long start = System.nanoTime();
		String outcome = "unexpected";
		try {
			Domain domain;
			try {
				domain = filter == null ? null : Domain.valueOf(filter);
			}
			catch (IllegalArgumentException e) {
				throw new ApiException(CommonErrorCode.VALIDATION_FAILED);
			}
			var analysis = service.latest();
			var response = BaseResponse.success(project.apply(analysis.analysisData(), domain));
			outcome = analysis.analysisAvailable() ? "available" : "missing";
			return analysis.analysisAvailable() ? response : new BaseResponse<>(true, response.code(),
					"아직 생성된 학습 분석 결과가 없습니다.", response.result());
		}
		catch (ApiException e) {
			outcome = e.code().code() + "/" + e.code();
			throw e;
		}
		finally {
			log.info("api={} outcome={} durationMs={}", api, outcome, (System.nanoTime() - start) / 1_000_000);
		}
	}
}
