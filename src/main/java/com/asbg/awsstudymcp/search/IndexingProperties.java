package com.asbg.awsstudymcp.search;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** queueUrl이 비어 있으면 인덱싱 이벤트를 발행하지 않는다. */
@ConfigurationProperties("app.indexing")
public record IndexingProperties(String queueUrl) {
}
