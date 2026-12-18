package com.asbg.awsstudymcp.study;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.*;

class StudyTimingTest {

	@Test
	void logsGenerationErrorCodeWithoutIncludingExceptionMessage() {
		var logger = (Logger) LoggerFactory.getLogger(StudyTiming.class);
		var appender = new ListAppender<ILoggingEvent>();
		appender.start();
		logger.addAppender(appender);
		try {
			var failure = new GenerationException(GenerationException.Code.AI_INPUT_TOO_LARGE, "private prompt");
			assertSame(failure, assertThrows(GenerationException.class,
					() -> StudyTiming.measure("dialogue_summary", () -> { throw failure; })));

			var event = appender.list.getFirst();
			assertTrue(event.getKeyValuePairs().stream().anyMatch(
					pair -> pair.key.equals("errorCode") && pair.value.equals("AI_INPUT_TOO_LARGE")));
			assertFalse(event.getFormattedMessage().contains("private prompt"));
			assertNull(event.getThrowableProxy());
		} finally {
			logger.detachAppender(appender);
			appender.stop();
		}
	}
}
