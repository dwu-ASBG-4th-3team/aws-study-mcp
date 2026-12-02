package com.asbg.awsstudymcp.common;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 요청마다 서버가 requestId를 새로 만들어 로그(MDC)와 응답 헤더에 넣는다.
 * 클라이언트가 보낸 X-Request-Id는 다른 요청과 겹칠 수 있어 clientRequestId로 따로 남긴다.
 * 인증 필터보다 먼저 실행되어야 401 응답에도 requestId가 남는다.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIdFilter extends OncePerRequestFilter {

	public static final String HEADER = "X-Request-Id";
	public static final String MDC_KEY = "requestId";
	public static final String CLIENT_MDC_KEY = "clientRequestId";

	private static final Logger log = LoggerFactory.getLogger(RequestIdFilter.class);
	// 클라이언트가 보낸 값은 로그에 그대로 들어가므로 안전한 문자만 허용한다.
	private static final Pattern VALID = Pattern.compile("[A-Za-z0-9._-]{1,64}");
	private static final String HEALTH_PATH = "/api/health";

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		String requestId = UUID.randomUUID().toString();
		MDC.put(MDC_KEY, requestId);
		String clientRequestId = clientRequestId(request.getHeader(HEADER));
		if (clientRequestId != null) {
			MDC.put(CLIENT_MDC_KEY, clientRequestId);
		}
		response.setHeader(HEADER, requestId);
		long start = System.nanoTime();
		try {
			chain.doFilter(request, response);
		}
		finally {
			logRequest(request, response, start);
			MDC.remove(MDC_KEY);
			MDC.remove(CLIENT_MDC_KEY);
		}
	}

	static String clientRequestId(String header) {
		return header != null && VALID.matcher(header).matches() ? header : null;
	}

	// ALB 헬스체크는 30초마다 와서 로그를 남기지 않는다.
	private static void logRequest(HttpServletRequest request, HttpServletResponse response, long start) {
		String path = request.getRequestURI().substring(request.getContextPath().length());
		if (path.startsWith(HEALTH_PATH)) {
			return;
		}
		log.atInfo()
			.addKeyValue("method", request.getMethod())
			.addKeyValue("path", path)
			.addKeyValue("status", response.getStatus())
			.addKeyValue("durationMs", (System.nanoTime() - start) / 1_000_000)
			.log("HTTP 요청 처리");
	}

}
