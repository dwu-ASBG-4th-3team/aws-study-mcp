package com.asbg.awsstudymcp.auth;

import java.io.IOException;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@Component
@Profile("!local")
public class McpBearerAuthFilter extends OncePerRequestFilter {

	private final CognitoAccessTokenVerifier verifier;
	private final McpOAuthMetadata metadata;

	public McpBearerAuthFilter(CognitoAccessTokenVerifier verifier, McpOAuthMetadata metadata) {
		this.verifier = verifier;
		this.metadata = metadata;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		return !(request.getContextPath() + "/mcp").equals(request.getRequestURI());
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		try {
			String sub = verifier.extractSub(request.getHeader(HttpHeaders.AUTHORIZATION));
			request.setAttribute(CognitoCurrentUserProvider.USER_ID_ATTRIBUTE, sub);
		}
		catch (ApiException e) {
			// 필터 예외는 @RestControllerAdvice를 거치지 않으므로 여기서 상태를 확정한다.
			response.setStatus(e.code().httpStatus());
			if (e.code() == CommonErrorCode.UNAUTHORIZED) {
				response.setHeader(HttpHeaders.WWW_AUTHENTICATE,
						"Bearer resource_metadata=\"" + metadata.metadataUrl() + "\"");
			}
			return;
		}
		chain.doFilter(request, response);
	}

}
