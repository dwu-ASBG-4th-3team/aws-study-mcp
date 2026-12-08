package com.asbg.awsstudymcp.auth;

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

	@Test
	void healthCheckRemainsPublicInProductionProfile() throws Exception {
		mvc.perform(get("/api/health"))
			.andExpect(status().isOk());
	}

}
