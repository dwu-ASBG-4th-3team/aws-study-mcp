package com.asbg.awsstudymcp.auth;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;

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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.asbg.awsstudymcp.common.pagination.CursorPageRes;
import com.asbg.awsstudymcp.qa.QaController;
import com.asbg.awsstudymcp.qa.QaService;

import tools.jackson.databind.json.JsonMapper;

class BearerAuthFilterTest {

	private final JwtDecoder decoder = mock(JwtDecoder.class);
	private final QaService qaService = mock(QaService.class);
	private final McpOAuthMetadata metadata = new McpOAuthMetadata("https://mcp.example.com/mcp",
			new CognitoJwtProperties("https://cognito.example.com/pool", "app-client"));
	private final MockMvc mvc = MockMvcBuilders
		.standaloneSetup(new QaController(qaService, new CognitoCurrentUserProvider()), new HealthEndpoint())
		.addFilters(new BearerAuthFilter(new CognitoAccessTokenVerifier(decoder, "app-client"), metadata,
				JsonMapper.builder().build()))
		.build();

	@Test
	void validTokenPassesVerifiedSubToQaApi() throws Exception {
		Jwt jwt = Jwt.withTokenValue("good")
			.header("alg", "RS256")
			.claim("sub", "user-123")
			.claim("token_use", "access")
			.claim("client_id", "app-client")
			.expiresAt(Instant.now().plusSeconds(600))
			.build();
		when(decoder.decode("good")).thenReturn(jwt);
		when(qaService.list("user-123", null, null, null)).thenReturn(new CursorPageRes<>(List.of(), null));

		mvc.perform(get("/api/qa").header(HttpHeaders.AUTHORIZATION, "Bearer good"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.isSuccess").value(true))
			.andExpect(jsonPath("$.result.items").isEmpty());
		verify(qaService).list("user-123", null, null, null);
	}

	@Test
	void encodedApiPathKeepsWebTokenAuthentication() throws Exception {
		Jwt jwt = Jwt.withTokenValue("web")
			.header("alg", "RS256")
			.claim("sub", "user-123")
			.claim("token_use", "access")
			.claim("client_id", "app-client")
			.expiresAt(Instant.now().plusSeconds(600))
			.build();
		when(decoder.decode("web")).thenReturn(jwt);

		// 등록된 핸들러는 없지만 404는 인증 필터가 토큰을 허용했다는 뜻이다.
		mvc.perform(get("/api/sessions/abc%20def").header(HttpHeaders.AUTHORIZATION, "Bearer web"))
			.andExpect(status().isNotFound());
	}

	@Test
	void invalidTokenReturnsApi401WithoutCallingService() throws Exception {
		when(decoder.decode("bad")).thenThrow(new BadJwtException("invalid signature"));

		mvc.perform(get("/api/qa").header(HttpHeaders.AUTHORIZATION, "Bearer bad"))
			.andExpect(status().isUnauthorized())
			.andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
			.andExpect(jsonPath("$.isSuccess").value(false))
			.andExpect(jsonPath("$.code").value("COMMON_401"))
			.andExpect(jsonPath("$.message").value("인증이 필요합니다."));
		verifyNoInteractions(qaService);
	}

	@Test
	void missingTokenReturnsApi401() throws Exception {
		mvc.perform(get("/api/qa"))
			.andExpect(status().isUnauthorized())
			.andExpect(jsonPath("$.code").value("COMMON_401"));
		verifyNoInteractions(qaService);
	}

	@Test
	void jwksFailureReturns503WithoutLoginChallenge() throws Exception {
		when(decoder.decode("unavailable")).thenThrow(new JwtException("JWKS unavailable"));

		mvc.perform(get("/api/qa").header(HttpHeaders.AUTHORIZATION, "Bearer unavailable"))
			.andExpect(status().isServiceUnavailable())
			.andExpect(header().doesNotExist(HttpHeaders.WWW_AUTHENTICATE))
			.andExpect(jsonPath("$.code").value("COMMON_503"));
		verifyNoInteractions(qaService);
	}

	@Test
	void healthCheckRemainsPublic() throws Exception {
		mvc.perform(get("/api/health"))
			.andExpect(status().isOk());
	}

	@ParameterizedTest
	@ValueSource(strings = { "/x/../api/qa", "/api/health/../qa", "/%61pi/qa", "/api;x=1/qa" })
	void alternateApiPathsStillRequireToken(String path) throws Exception {
		mvc.perform(get(path))
			.andExpect(status().isUnauthorized());
		verifyNoInteractions(qaService);
	}

	// 처리기가 없는 구성이라 404면 인증 필터를 통과한 것이다.
	@ParameterizedTest
	@ValueSource(strings = { "/api/swagger-ui.html", "/api/swagger-ui/index.html", "/api/swagger-ui/swagger-ui-bundle.js",
			"/api/v3/api-docs", "/api/v3/api-docs/swagger-config" })
	void swaggerPathsArePublic(String path) throws Exception {
		mvc.perform(get(path))
			.andExpect(status().isNotFound());
	}

	@ParameterizedTest
	@ValueSource(strings = { "/api/swagger-ui/../qa", "/api/swagger-ui/..", "/api/swagger-ui/..;/qa",
			"/api/swagger-ui/%2e%2e/qa", "/api/swagger-ui/a/b", "/api/swagger-ui/", "/api/v3/api-docs/other",
			"/api/swagger-uix" })
	void pathsAroundSwaggerStillRequireToken(String path) throws Exception {
		mvc.perform(get(path))
			.andExpect(status().isUnauthorized());
		verifyNoInteractions(qaService);
	}

	@RestController
	static class HealthEndpoint {

		@GetMapping("/api/health")
		String health() {
			return "UP";
		}

	}

}
