package com.asbg.awsstudymcp.study;

import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.asbg.awsstudymcp.common.ApiException;

final class StudyTiming {

	private static final Logger log = LoggerFactory.getLogger(StudyTiming.class);

	private StudyTiming() {
	}

	static <T> T measure(String stage, Supplier<T> action) {
		long started = System.nanoTime();
		try {
			T value = action.get();
			log.atInfo().addKeyValue("stage", stage).addKeyValue("success", true)
				.addKeyValue("durationMs", elapsedMs(started)).log("AI 처리 단계");
			return value;
		} catch (RuntimeException failure) {
			var event = log.atWarn().addKeyValue("stage", stage).addKeyValue("success", false)
				.addKeyValue("durationMs", elapsedMs(started));
			if (failure instanceof ApiException apiError) {
				event.addKeyValue("errorCode", apiError.code().code());
			} else if (failure instanceof GenerationException generationError) {
				event.addKeyValue("errorCode", generationError.getCode().name());
			}
			event.log("AI 처리 단계");
			throw failure;
		}
	}

	private static long elapsedMs(long started) {
		return (System.nanoTime() - started) / 1_000_000;
	}
}
