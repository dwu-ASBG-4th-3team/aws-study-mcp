package com.asbg.awsstudymcp.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;

/** Cognito Access Token을 검증하고 검증된 사용자 ID를 반환한다. */
public class CognitoAccessTokenVerifier {

	private static final Logger log = LoggerFactory.getLogger(CognitoAccessTokenVerifier.class);

	private final JwtDecoder decoder;
	private final String clientId;

	public CognitoAccessTokenVerifier(JwtDecoder decoder, String clientId) {
		this.decoder = decoder;
		this.clientId = clientId;
	}

	/** 요청의 Authorization 헤더 값 전체를 받는다. 토큰 오류는 401, JWKS 장애는 503을 던진다. */
	public String extractSub(String authorizationHeader) {
		return extractSub(authorizationHeader, null);
	}

	/** MCP 요청은 메타데이터에 공개한 리소스 URL이 토큰의 audience에 있어야 한다. */
	public String extractSubForResource(String authorizationHeader, String requiredAudience) {
		if (requiredAudience == null || requiredAudience.isBlank()) {
			throw new IllegalArgumentException("requiredAudience must not be blank");
		}
		return extractSub(authorizationHeader, requiredAudience);
	}

	private String extractSub(String authorizationHeader, String requiredAudience) {
		if (authorizationHeader == null || !authorizationHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
			throw unauthorized();
		}
		String token = authorizationHeader.substring(7).trim();
		if (token.isEmpty() || token.contains(" ")) {
			throw unauthorized();
		}
		try {
			Jwt jwt = decoder.decode(token);
			if (jwt.getExpiresAt() == null || !"access".equals(jwt.getClaimAsString("token_use"))
					|| !clientId.equals(jwt.getClaimAsString("client_id"))
					|| (requiredAudience != null && (jwt.getAudience() == null
							|| !jwt.getAudience().contains(requiredAudience)))) {
				throw unauthorized();
			}
			String sub = jwt.getSubject();
			// Cognito client_credentials 토큰의 sub는 사용자 ID가 아니라 client_id이다.
			if (sub == null || sub.isBlank() || sub.equals(clientId)) {
				throw unauthorized();
			}
			return sub;
		}
		catch (BadJwtException e) {
			throw unauthorized();
		}
		catch (JwtException e) {
			log.error("Cognito JWT 검증에 필요한 키를 조회하지 못했습니다.", e);
			throw new ApiException(CommonErrorCode.AUTH_SERVICE_UNAVAILABLE);
		}
	}

	private static ApiException unauthorized() {
		return new ApiException(CommonErrorCode.UNAUTHORIZED);
	}

}
