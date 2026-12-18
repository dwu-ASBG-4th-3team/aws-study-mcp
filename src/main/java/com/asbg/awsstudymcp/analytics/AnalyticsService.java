package com.asbg.awsstudymcp.analytics;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.asbg.awsstudymcp.auth.CurrentUserProvider;
import com.asbg.awsstudymcp.common.ApiException;

import software.amazon.awssdk.core.exception.ApiCallAttemptTimeoutException;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

@Service
public class AnalyticsService {
	private final CurrentUserProvider user;
	private final S3Client s3;
	private final AnalyticsParser parser;
	private final String bucket;

	AnalyticsService(CurrentUserProvider user, S3Client s3, AnalyticsParser parser,
			@Value("${app.analytics.bucket:}") String bucket) {
		this.user = user;
		this.s3 = s3;
		this.parser = parser;
		this.bucket = bucket;
	}

	public record Analysis(boolean analysisAvailable, AnalyticsResult analysisData) {}

	public Analysis latest() {
		String id = user.currentUserId();
		if (bucket.isBlank()) {
			throw new ApiException(AnalyticsErrorCode.CONFIG);
		}
		long deadline = System.nanoTime() + AnalyticsConfig.TIMEOUT.toNanos();
		for (int attempt = 1; ; attempt++) {
			Duration budget = remaining(deadline);
			var request = GetObjectRequest.builder().bucket(bucket).key("results/users/" + id + "/latest.json")
				.overrideConfiguration(c -> c.apiCallTimeout(budget)).build();
			try {
				var bytes = s3.getObjectAsBytes(request);
				remaining(deadline);
				var data = parser.parse(bytes.asByteArrayUnsafe(), id);
				remaining(deadline);
				return new Analysis(true, data);
			}
			catch (ApiCallTimeoutException | ApiCallAttemptTimeoutException timeout) {
				throw new ApiException(AnalyticsErrorCode.TIMEOUT);
			}
			catch (S3Exception e) {
				remaining(deadline);
				int status = e.statusCode();
				String code = e.awsErrorDetails() == null ? null : e.awsErrorDetails().errorCode();
				if (status == 404 && (e instanceof NoSuchKeyException || "NoSuchKey".equals(code))) {
					return new Analysis(false, null);
				}
				if (status == 403 || !(status == 429 || status == 500 || status == 502 || status == 503
						|| status == 504 || e.isThrottlingException())) {
					throw new ApiException(AnalyticsErrorCode.CONFIG);
				}
				if (attempt == 3) {
					throw new ApiException(AnalyticsErrorCode.UNAVAILABLE);
				}
				backoff(attempt, remaining(deadline));
			}
			catch (SdkException e) {
				throw new ApiException(AnalyticsErrorCode.CONFIG);
			}
		}
	}

	private static Duration remaining(long deadline) {
		long nanos = deadline - System.nanoTime();
		if (nanos <= 0) {
			throw new ApiException(AnalyticsErrorCode.TIMEOUT);
		}
		return Duration.ofNanos(nanos);
	}

	private static void backoff(int attempt, Duration budget) {
		long delay = ThreadLocalRandom.current().nextLong(50, 101) * attempt;
		if (delay >= budget.toMillis()) {
			throw new ApiException(AnalyticsErrorCode.TIMEOUT);
		}
		try {
			Thread.sleep(delay);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new ApiException(AnalyticsErrorCode.UNAVAILABLE);
		}
	}
}
