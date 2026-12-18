 package com.asbg.awsstudymcp.auth;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest(properties = {
		"app.auth.cognito.issuer-uri=https://cognito-idp.ap-northeast-2.amazonaws.com/ap-northeast-2_7ivw5PWWi",
		"app.auth.cognito.client-id=app-client",
		"app.auth.mcp.public-url=https://d2wpgxbf6jk67.cloudfront.net/mcp",
		"app.dynamodb.table-name=auth-test",
		"app.dynamodb.region=ap-northeast-2"
})
@ActiveProfiles("auth-test")
class McpOAuthIntegrationTest {

	@Autowired
	WebApplicationContext context;

	@Autowired
	BearerAuthFilter filter;

	private MockMvc mvc;

	@BeforeEach
	void setUp() {
		mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
	}

	@Test
	void metadataRouteIsPublicInProductionProfile() throws Exception {
		mvc.perform(get(McpOAuthMetadata.PATH))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.resource").value("https://d2wpgxbf6jk67.cloudfront.net/mcp"))
			.andExpect(jsonPath("$.authorization_servers[0]")
					.value("https://cognito-idp.ap-northeast-2.amazonaws.com/ap-northeast-2_7ivw5PWWi"));
	}

	@Test
	void mcpRouteChallengesWithoutTokenInProductionProfile() throws Exception {
		mvc.perform(post("/mcp"))
			.andExpect(status().isUnauthorized())
			.andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE,
					"Bearer resource_metadata=\"https://d2wpgxbf6jk67.cloudfront.net/.well-known/oauth-protected-resource/mcp\""));
	}

	@Test
	void qaApiChallengesWithoutTokenInProductionProfile() throws Exception {
		mvc.perform(get("/api/qa"))
			.andExpect(status().isUnauthorized())
			.andExpect(jsonPath("$.code").value("COMMON_401"));
	}

	@Test
	void apiDocsArePublicInProductionProfile() throws Exception {
		mvc.perform(get("/api/v3/api-docs"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.paths['/api/qa']").exists());
		mvc.perform(get("/api/v3/api-docs/swagger-config"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.url").value("/api/v3/api-docs"));
		mvc.perform(get("/api/swagger-ui.html"))
			.andExpect(status().is3xxRedirection())
			.andExpect(header().string(HttpHeaders.LOCATION, "/api/swagger-ui/index.html"));
	}

	// CloudFront가 Host를 내부 ALB 주소로 바꿔 보내도 문서에는 내부 주소가 나오지 않고, 연 주소 기준(상대 경로)으로 요청한다.
	@Test
	void apiDocsDoNotExposeInternalHost() throws Exception {
		String internalHost = "internal-clfqa-dev-alb-123456789.ap-northeast-2.elb.amazonaws.com";

		var body = mvc.perform(get("/api/v3/api-docs").with(request -> {
				request.setServerName(internalHost);
				return request;
			}))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.servers.length()").value(1))
			.andExpect(jsonPath("$.servers[0].url").value("/"))
			.andReturn().getResponse().getContentAsString();

		assertFalse(body.contains(internalHost));
		assertFalse(body.contains("elb.amazonaws.com"));
	}

	@Test
	void healthCheckRemainsPublicInProductionProfile() throws Exception {
		mvc.perform(get("/api/health"))
			.andExpect(status().isOk());
	}

}
