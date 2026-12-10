package com.asbg.awsstudymcp.auth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.BaseResponse;
import com.asbg.awsstudymcp.common.CommonErrorCode;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

@Component
@Profile("!local")
public class BearerAuthFilter extends OncePerRequestFilter {

	private static final Set<String> PUBLIC_PATHS = Set.of(McpOAuthMetadata.PATH, "/api/health",
			"/api/health/liveness", "/api/health/readiness");

	private final CognitoAccessTokenVerifier verifier;
	private final McpOAuthMetadata metadata;
	private final JsonMapper jsonMapper;

	public BearerAuthFilter(CognitoAccessTokenVerifier verifier, McpOAuthMetadata metadata, JsonMapper jsonMapper) {
		this.verifier = verifier;
		this.metadata = metadata;
		this.jsonMapper = jsonMapper;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		String path = request.getRequestURI().substring(request.getContextPath().length());
		// 명시한 공개 경로만 제외한다. 변형 URI가 보호 대상에 매핑되더라도 인증을 거친다.
		return PUBLIC_PATHS.contains(path);
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		try {
			String sub = verifier.extractSub(request.getHeader(HttpHeaders.AUTHORIZATION));
			request.setAttribute(CognitoCurrentUserProvider.USER_ID_ATTRIBUTE, sub);
		}
		catch (ApiException e) {
			response.setStatus(e.code().httpStatus());
			if (isMcpRequest(request)) {
				if (e.code() == CommonErrorCode.UNAUTHORIZED) {
					response.setHeader(HttpHeaders.WWW_AUTHENTICATE,
							"Bearer resource_metadata=\"" + metadata.metadataUrl() + "\"");
				}
				return;
			}
			response.setContentType(MediaType.APPLICATION_JSON_VALUE);
			response.setCharacterEncoding(StandardCharsets.UTF_8.name());
			if (e.code() == CommonErrorCode.UNAUTHORIZED) {
				response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
			}
			response.getWriter().write(jsonMapper.writeValueAsString(BaseResponse.failure(e.code().code(), e.getMessage())));
			return;
		}
		chain.doFilter(request, response);
	}

	private static boolean isMcpRequest(HttpServletRequest request) {
		String path = request.getRequestURI().substring(request.getContextPath().length());
		return path.equals("/mcp") || path.startsWith("/mcp/") || path.equals("/sse") || path.startsWith("/sse/");
	}

}
