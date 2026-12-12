package com.asbg.awsstudymcp.search;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = "app.indexing.queue-url=")
@ActiveProfiles("local")
class IndexingDisabledContextTest {

	@Autowired
	private IndexingPublisher publisher;

	@Test
	void startsWithoutQueueAndOnlyLogs() {
		assertThat(publisher).isInstanceOf(LoggingIndexingPublisher.class);
	}

}
