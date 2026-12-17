package com.asbg.awsstudymcp.analytics;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import software.amazon.awssdk.services.s3.S3Client;

@SpringBootTest(properties = "app.analytics.bucket=")
@ActiveProfiles("local")
class AnalyticsContextTest {
	@MockitoBean
	S3Client s3;

	@Test
	void swaggerAndMissingConfiguration(@Autowired WebApplicationContext context) throws Exception {
		var mvc = MockMvcBuilders.webAppContextSetup(context).build();
		mvc.perform(get("/api/v3/api-docs")).andExpect(status().isOk())
			.andExpect(jsonPath("$.paths['/api/analytics/summary'].get.responses['200']").exists())
			.andExpect(jsonPath("$.paths['/api/analytics/repeated-questions'].get.parameters[0].name").value("domain"));
		mvc.perform(get("/api/analytics/summary")).andExpect(status().isInternalServerError())
			.andExpect(jsonPath("$.code").value("ANALYTICS_001"));
		verifyNoInteractions(s3);
	}
}
