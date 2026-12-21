package com.asbg.awsstudymcp.auth;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.databind.json.JsonMapper;

class McpOAuthHttpTest {

	private static final String PUBLIC_URL = "https://mcp.example.com/mcp";
	private static final String ISSUER = "https://cognito-idp.ap-northeast-2.amazonaws.com/ap-northeast-2_example";
	private static final String METADATA_URL = "https://mcp.example.com/.well-known/oauth-protected-resource/mcp";

	private final JwtDecoder decoder = mock(JwtDecoder.class);
	private final McpOAuthMetadata metadata = new McpOAuthMetadata(PUBLIC_URL,
			new CognitoJwtProperties(ISSUER, "app-client"));
	private final MockMvc mvc = MockMvcBuilders
		.standaloneSetup(new McpProtectedResourceController(metadata), new McpEndpoint())
		.addFilters(new BearerAuthFilter(new CognitoAccessTokenVerifier(decoder, "app-client"), metadata,
				JsonMapper.builder().build()))
		.build();

	@Test
	void metadataIsPublicAndPointsAtCognitoIssuer() throws Exception {
		mvc.perform(get(McpOAuthMetadata.PATH))
			.andExpect(status().isOk())
			.andExpect(content().contentTypeCompatibleWith("application/json"))
			.andExpect(jsonPath("$.resource").value(PUBLIC_URL))
			.andExpect(jsonPath("$.authorization_servers[0]").value(ISSUER));
	}

	@Test
	void missingTokenChallengesWithPublicMetadataUrl() throws Exception {
		mvc.perform(post("/mcp"))
			.andExpect(status().isUnauthorized())
			.andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE,
					"Bearer resource_metadata=\"" + METADATA_URL + "\""));
	}

	@Test
	void invalidTokenGetsSameChallenge() throws Exception {
		when(decoder.decode("bad")).thenThrow(new BadJwtException("invalid signature"));
		mvc.perform(post("/mcp").header(HttpHeaders.AUTHORIZATION, "Bearer bad"))
			.andExpect(status().isUnauthorized())
			.andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE,
					"Bearer resource_metadata=\"" + METADATA_URL + "\""));
	}

	@Test
	void jwksFailureReturns503WithoutLoginChallenge() throws Exception {
		when(decoder.decode("unavailable")).thenThrow(new JwtException("JWKS unavailable"));
		mvc.perform(post("/mcp").header(HttpHeaders.AUTHORIZATION, "Bearer unavailable"))
			.andExpect(status().isServiceUnavailable())
			.andExpect(header().doesNotExist(HttpHeaders.WWW_AUTHENTICATE));
	}

	@Test
	void validTokenExposesVerifiedSubToMcpHandler() throws Exception {
		Jwt jwt = Jwt.withTokenValue("good")
			.header("alg", "RS256")
			.claim("sub", "user-123")
			.claim("token_use", "access")
			.claim("client_id", "app-client")
			.claim("aud", PUBLIC_URL)
			.expiresAt(Instant.now().plusSeconds(600))
			.build();
		when(decoder.decode("good")).thenReturn(jwt);
		mvc.perform(post("/mcp").header(HttpHeaders.AUTHORIZATION, "Bearer good"))
			.andExpect(status().isOk())
			.andExpect(content().string("user-123"));
	}

	@ParameterizedTest
	@ValueSource(strings = { "/mcp", "/mcp;x=1", "/%6dcp", "/mcp/message", "/sse", "/api/../mcp",
			"/api/%2e%2e/mcp" })
	void tokenWithoutAudienceCannotAccessMcpOrPathVariants(String path) throws Exception {
		Jwt jwt = Jwt.withTokenValue("unbound")
			.header("alg", "RS256")
			.claim("sub", "user-123")
			.claim("token_use", "access")
			.claim("client_id", "app-client")
			.expiresAt(Instant.now().plusSeconds(600))
			.build();
		when(decoder.decode("unbound")).thenReturn(jwt);

		mvc.perform(post(path).header(HttpHeaders.AUTHORIZATION, "Bearer unbound"))
			.andExpect(status().isUnauthorized())
			.andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE,
					"Bearer resource_metadata=\"" + METADATA_URL + "\""));
	}

	@Test
	void tokenForAnotherResourceCannotAccessMcp() throws Exception {
		Jwt jwt = Jwt.withTokenValue("other-resource")
			.header("alg", "RS256")
			.claim("sub", "user-123")
			.claim("token_use", "access")
			.claim("client_id", "app-client")
			.claim("aud", "https://other.example.com/mcp")
			.expiresAt(Instant.now().plusSeconds(600))
			.build();
		when(decoder.decode("other-resource")).thenReturn(jwt);

		mvc.perform(post("/mcp").header(HttpHeaders.AUTHORIZATION, "Bearer other-resource"))
			.andExpect(status().isUnauthorized());
	}

	@ParameterizedTest
	@ValueSource(strings = { "/mcp;x=1", "/x/../mcp", "/%6dcp", "/mcp/message", "/sse" })
	void alternateMcpPathsStillRequireToken(String path) throws Exception {
		mvc.perform(post(path))
			.andExpect(status().isUnauthorized());
	}

	@Test
	void publicUrlMustBeCanonicalHttpsMcpUrl() {
		assertThatThrownBy(() -> new McpOAuthMetadata("http://mcp.example.com/mcp",
				new CognitoJwtProperties(ISSUER, "app-client"))).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new McpOAuthMetadata("https://mcp.example.com/other",
				new CognitoJwtProperties(ISSUER, "app-client"))).isInstanceOf(IllegalArgumentException.class);
	}

	@RestController
	static class McpEndpoint {

		private final CognitoCurrentUserProvider currentUser = new CognitoCurrentUserProvider();

		@PostMapping("/mcp")
		String handle() {
			return currentUser.currentUserId();
		}

	}

}
