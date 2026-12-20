package com.asbg.awsstudymcp.auth;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.regex.Pattern;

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
			"/api/health/liveness", "/api/health/readiness", "/api/swagger-ui.html", "/api/v3/api-docs",
			"/api/v3/api-docs/swagger-config");
	// Swagger UI의 정적 파일. 파일 이름 한 단계만 허용해 "..", ";", "%"가 든 경로는 인증을 거친다.
	private static final Pattern SWAGGER_UI_FILE = Pattern.compile("/api/swagger-ui/[\\w-]+(\\.[\\w-]+)*");
	private static final Pattern ENCODED_OCTET = Pattern.compile("%[0-9a-fA-F]{2}");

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
		return PUBLIC_PATHS.contains(path) || SWAGGER_UI_FILE.matcher(path).matches();
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		String path = request.getRequestURI().substring(request.getContextPath().length());
		// /api/../mcp 같은 변형도 API 토큰으로 통과하지 않도록 모호한 경로는 MCP audience를 검사한다.
		boolean apiRequest = isApiRequest(path);
		try {
			String header = request.getHeader(HttpHeaders.AUTHORIZATION);
			String sub = apiRequest ? verifier.extractSub(header)
					: verifier.extractSubForResource(header, metadata.resource());
			request.setAttribute(CognitoCurrentUserProvider.USER_ID_ATTRIBUTE, sub);
		}
		catch (ApiException e) {
			response.setStatus(e.code().httpStatus());
			if (!apiRequest) {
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

	private static boolean isApiRequest(String path) {
		try {
			String decoded = path;
			for (int i = 0; i < 4 && ENCODED_OCTET.matcher(decoded).find(); i++) {
				decoded = URLDecoder.decode(decoded, StandardCharsets.UTF_8);
			}
			if (ENCODED_OCTET.matcher(decoded).find()) {
				return false;
			}
			decoded = decoded.replace('\\', '/');
			if (!decoded.equals("/api") && !decoded.startsWith("/api/")) {
				return false;
			}
			for (String segment : decoded.split("/")) {
				String name = segment.split(";", 2)[0];
				if (name.equals(".") || name.equals("..")) {
					return false;
				}
			}
			return true;
		}
		catch (IllegalArgumentException e) {
			return false;
		}
	}

}
