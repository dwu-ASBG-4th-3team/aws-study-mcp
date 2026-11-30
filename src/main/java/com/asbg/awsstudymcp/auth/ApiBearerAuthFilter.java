package com.asbg.awsstudymcp.auth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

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
public class ApiBearerAuthFilter extends OncePerRequestFilter {

	private final CognitoAccessTokenVerifier verifier;
	private final JsonMapper jsonMapper;

	public ApiBearerAuthFilter(CognitoAccessTokenVerifier verifier, JsonMapper jsonMapper) {
		this.verifier = verifier;
		this.jsonMapper = jsonMapper;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		String path = request.getRequestURI().substring(request.getContextPath().length());
		if (path.equals("/api/health") || path.startsWith("/api/health/")) {
			return true;
		}
		return !path.equals("/api") && !path.startsWith("/api/");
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

}
