package com.asbg.awsstudymcp.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

class CognitoAccessTokenVerifierTest {

	private static final String CLIENT_ID = "app-client";
	private static HttpServer jwksServer;
	private static KeyPair keyPair;
	private static String issuer;
	private static CognitoAccessTokenVerifier verifier;

	@BeforeAll
	static void setUp() throws Exception {
		KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
		generator.initialize(2048);
		keyPair = generator.generateKeyPair();
		RSAKey publicJwk = new RSAKey.Builder((RSAPublicKey) keyPair.getPublic()).keyID("test-key").build();
		byte[] jwks = new JWKSet(publicJwk).toString().getBytes(StandardCharsets.UTF_8);
		jwksServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		jwksServer.createContext("/pool/.well-known/jwks.json", exchange -> {
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, jwks.length);
			try (var body = exchange.getResponseBody()) {
				body.write(jwks);
			}
		});
		jwksServer.start();
		issuer = "http://localhost:" + jwksServer.getAddress().getPort() + "/pool";
		CognitoJwtProperties properties = new CognitoJwtProperties(issuer, CLIENT_ID);
		CognitoJwtConfig config = new CognitoJwtConfig();
		verifier = config.cognitoAccessTokenVerifier(config.cognitoJwtDecoder(properties), properties);
	}

	@AfterAll
	static void tearDown() {
		jwksServer.stop(0);
	}

	@Test
	void validAccessTokenReturnsSub() throws Exception {
		assertThat(verifier.extractSub("Bearer " + token(issuer, "access", CLIENT_ID,
				"user-123", Instant.now().plusSeconds(600), keyPair))).isEqualTo("user-123");
	}

	@Test
	void mcpTokenMustBeBoundToRequestedResource() throws Exception {
		String resource = "https://mcp.example.com/mcp";
		String bound = "Bearer " + token(issuer, "access", CLIENT_ID, "user-123",
				Instant.now().plusSeconds(600), keyPair, resource);
		String unbound = "Bearer " + token(issuer, "access", CLIENT_ID, "user-123",
				Instant.now().plusSeconds(600), keyPair);

		assertThat(verifier.extractSubForResource(bound, resource)).isEqualTo("user-123");
		assertUnauthorizedResource(bound, "https://other.example.com/mcp");
		assertUnauthorizedResource(unbound, resource);
		assertThat(verifier.extractSub(unbound)).isEqualTo("user-123");
	}

	@Test
	void rejectsMissingOrMalformedAuthorizationHeader() {
		assertUnauthorized(null);
		assertUnauthorized("");
		assertUnauthorized("Basic abc");
		assertUnauthorized("Bearer ");
		assertUnauthorized("Bearer abc def");
	}

	@Test
	void rejectsWrongTokenTypeClientIssuerAndExpiry() throws Exception {
		assertUnauthorized("Bearer " + token(issuer, "id", CLIENT_ID, "user-123",
				Instant.now().plusSeconds(600), keyPair));
		assertUnauthorized("Bearer " + token(issuer, "access", "another-client", "user-123",
				Instant.now().plusSeconds(600), keyPair));
		assertUnauthorized("Bearer " + token("https://wrong-issuer.example/pool", "access", CLIENT_ID,
				"user-123", Instant.now().plusSeconds(600), keyPair));
		assertUnauthorized("Bearer " + token(issuer, "access", CLIENT_ID, "user-123",
				Instant.now().minusSeconds(600), keyPair));
		assertUnauthorized("Bearer " + token(issuer, "access", CLIENT_ID, "",
				Instant.now().plusSeconds(600), keyPair));
		assertUnauthorized("Bearer " + token(issuer, "access", CLIENT_ID, CLIENT_ID,
				Instant.now().plusSeconds(600), keyPair));
		assertUnauthorized("Bearer " + token(issuer, "access", CLIENT_ID, "user-123", null, keyPair));
	}

	@Test
	void rejectsTokenWithUnknownSigningKey() throws Exception {
		KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
		generator.initialize(2048);
		assertUnauthorized("Bearer " + token(issuer, "access", CLIENT_ID, "user-123",
				Instant.now().plusSeconds(600), generator.generateKeyPair()));
	}

	@Test
	void jwksLookupFailureIsServiceUnavailableInsteadOfUnauthorized() {
		JwtDecoder unavailable = token -> {
			throw new JwtException("JWKS request failed");
		};
		CognitoAccessTokenVerifier verifier = new CognitoAccessTokenVerifier(unavailable, CLIENT_ID);
		assertThatThrownBy(() -> verifier.extractSub("Bearer token"))
			.isInstanceOf(ApiException.class)
			.satisfies(error -> assertThat(((ApiException) error).code())
					.isEqualTo(CommonErrorCode.AUTH_SERVICE_UNAVAILABLE));
	}

	@Test
	void failingJwksEndpointIsServiceUnavailable() throws Exception {
		HttpServer failingServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		failingServer.createContext("/pool/.well-known/jwks.json", exchange -> {
			exchange.sendResponseHeaders(503, -1);
			exchange.close();
		});
		failingServer.start();
		try {
			String failingIssuer = "http://localhost:" + failingServer.getAddress().getPort() + "/pool";
			CognitoJwtProperties properties = new CognitoJwtProperties(failingIssuer, CLIENT_ID);
			CognitoJwtConfig config = new CognitoJwtConfig();
			CognitoAccessTokenVerifier failingVerifier = config.cognitoAccessTokenVerifier(
					config.cognitoJwtDecoder(properties), properties);
			assertThatThrownBy(() -> failingVerifier.extractSub("Bearer " + token(failingIssuer, "access",
					CLIENT_ID, "user-123", Instant.now().plusSeconds(600), keyPair)))
				.isInstanceOf(ApiException.class)
				.satisfies(error -> assertThat(((ApiException) error).code())
						.isEqualTo(CommonErrorCode.AUTH_SERVICE_UNAVAILABLE));
		}
		finally {
			failingServer.stop(0);
		}
	}

	private static String token(String tokenIssuer, String tokenUse, String clientId, String sub,
			Instant expiresAt, KeyPair signingKey) throws Exception {
		return token(tokenIssuer, tokenUse, clientId, sub, expiresAt, signingKey, null);
	}

	private static String token(String tokenIssuer, String tokenUse, String clientId, String sub,
			Instant expiresAt, KeyPair signingKey, String audience) throws Exception {
		JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
			.issuer(tokenIssuer)
			.subject(sub)
			.claim("token_use", tokenUse)
			.claim("client_id", clientId)
			.issueTime(new Date());
		if (expiresAt != null) {
			claims.expirationTime(Date.from(expiresAt));
		}
		if (audience != null) {
			claims.audience(audience);
		}
		SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("test-key").build(),
				claims.build());
		jwt.sign(new RSASSASigner(signingKey.getPrivate()));
		return jwt.serialize();
	}

	private static void assertUnauthorized(String authorizationHeader) {
		assertThatThrownBy(() -> verifier.extractSub(authorizationHeader))
			.isInstanceOf(ApiException.class)
			.satisfies(error -> assertThat(((ApiException) error).code()).isEqualTo(CommonErrorCode.UNAUTHORIZED));
	}

	private static void assertUnauthorizedResource(String authorizationHeader, String resource) {
		assertThatThrownBy(() -> verifier.extractSubForResource(authorizationHeader, resource))
			.isInstanceOf(ApiException.class)
			.satisfies(error -> assertThat(((ApiException) error).code()).isEqualTo(CommonErrorCode.UNAUTHORIZED));
	}

}
