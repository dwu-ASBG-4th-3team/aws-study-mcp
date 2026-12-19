package com.asbg.awsstudymcp.indexing;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.EmbeddingStatus;
import com.asbg.awsstudymcp.qa.enums.Rating;
import com.asbg.awsstudymcp.qa.enums.Verification;

import software.amazon.awssdk.core.document.Document;
import software.amazon.awssdk.services.s3vectors.model.ListOutputVector;

class S3VectorStoreTest {

	@Test
	void 메타데이터는_search_api_9절_키를_모두_넣는다() {
		var qa = new QaSnapshot("u1", "qa1", "가".repeat(250), Domain.TECH, Rating.CONFUSED, Verification.VERIFIED,
				Instant.parse("2026-12-01T00:00:00.999Z"), 3, EmbeddingStatus.PROCESSING, null, null, null, 0);

		var metadata = S3VectorStore.metadata(qa).asMap();

		assertThat(metadata).containsOnlyKeys("userId", "domain", "latestFeedback", "verification", "createdAt",
				"questionPreview", "qaVersion");
		assertThat(metadata.get("domain").asString()).isEqualTo("TECH");
		assertThat(metadata.get("createdAt").asNumber().longValue()).isEqualTo(1796083200L);
		assertThat(metadata.get("questionPreview").asString()).hasSize(S3VectorStore.QUESTION_PREVIEW_LENGTH);
		assertThat(metadata.get("qaVersion").asNumber().longValue()).isEqualTo(3L);
	}

	@Test
	void 피드백이_없으면_키를_생략한다() {
		var qa = new QaSnapshot("u1", "qa1", "q", Domain.TECH, null, Verification.UNVERIFIED, Instant.EPOCH, 1,
				null, null, null, null, 0);

		assertThat(S3VectorStore.metadata(qa).asMap()).doesNotContainKey("latestFeedback");
	}

	@Test
	void 목록의_메타데이터에서_userId와_qaVersion을_읽는다() {
		var full = ListOutputVector.builder().key("qa1")
			.metadata(Document.fromMap(Map.of("userId", Document.fromString("u1"), "qaVersion", Document.fromNumber(4))))
			.build();
		var empty = ListOutputVector.builder().key("qa2").build();

		assertThat(S3VectorStore.info(full)).isEqualTo(new VectorStore.VectorInfo("qa1", "u1", 4L));
		assertThat(S3VectorStore.info(empty)).isEqualTo(new VectorStore.VectorInfo("qa2", null, null));
	}

	@Test
	void 미리보기는_서로게이트_쌍을_자르지_않는다() {
		String question = "a".repeat(199) + "😀😀";

		assertThat(S3VectorStore.preview(question)).isEqualTo("a".repeat(199) + "😀");
	}

}
