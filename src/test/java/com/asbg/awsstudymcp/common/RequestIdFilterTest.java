package com.asbg.awsstudymcp.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

import jakarta.servlet.http.HttpServlet;

class RequestIdFilterTest {

	private static final String UUID_PATTERN = "[0-9a-f-]{36}";

	private final RequestIdFilter filter = new RequestIdFilter();

	@Test
	void generatesRequestIdWhenHeaderIsMissing() throws Exception {
		Seen seen = new Seen();
		MockHttpServletResponse response = run(new MockHttpServletRequest("POST", "/mcp"), seen);

		assertThat(seen.requestId.get()).matches(UUID_PATTERN);
		assertThat(seen.clientRequestId.get()).isNull();
		assertThat(response.getHeader(RequestIdFilter.HEADER)).isEqualTo(seen.requestId.get());
		assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isNull();
	}

	@Test
	void keepsValidIncomingIdAsClientRequestIdOnly() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/qa");
		request.addHeader(RequestIdFilter.HEADER, "client-123.abc_def");
		Seen seen = new Seen();

		MockHttpServletResponse response = run(request, seen);

		// 클라이언트 값은 다른 요청과 겹칠 수 있어 requestId로 쓰지 않는다.
		assertThat(seen.requestId.get()).matches(UUID_PATTERN);
		assertThat(seen.clientRequestId.get()).isEqualTo("client-123.abc_def");
		assertThat(response.getHeader(RequestIdFilter.HEADER)).isEqualTo(seen.requestId.get());
		assertThat(MDC.get(RequestIdFilter.CLIENT_MDC_KEY)).isNull();
	}

	@Test
	void sameClientIdStillGetsDistinctRequestIds() throws Exception {
		Seen first = new Seen();
		Seen second = new Seen();
		for (Seen seen : new Seen[] { first, second }) {
			MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
			request.addHeader(RequestIdFilter.HEADER, "same-id");
			run(request, seen);
		}

		assertThat(first.requestId.get()).isNotEqualTo(second.requestId.get());
	}

	@Test
	void ignoresUnsafeIncomingRequestId() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/qa");
		request.addHeader(RequestIdFilter.HEADER, "bad id\n{\"forged\":true}");
		Seen seen = new Seen();

		run(request, seen);

		assertThat(seen.requestId.get()).matches(UUID_PATTERN);
		assertThat(seen.clientRequestId.get()).isNull();
	}

	@Test
	void clearsMdcEvenWhenChainFails() {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
		request.addHeader(RequestIdFilter.HEADER, "client-1");
		MockFilterChain failing = new MockFilterChain(new HttpServlet() {
			@Override
			protected void service(jakarta.servlet.http.HttpServletRequest req,
					jakarta.servlet.http.HttpServletResponse res) {
				throw new IllegalStateException("boom");
			}
		});

		try {
			filter.doFilter(request, new MockHttpServletResponse(), failing);
		}
		catch (Exception expected) {
			// 예외는 그대로 전파되고 MDC만 정리되면 된다.
		}

		assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isNull();
		assertThat(MDC.get(RequestIdFilter.CLIENT_MDC_KEY)).isNull();
	}

	@Test
	void loggablePathUsesMatchedPatternInsteadOfIds() {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/qa/01JABCDEF");
		request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/qa/{qaId}");

		assertThat(RequestIdFilter.loggablePath(request, "/api/qa/01JABCDEF")).isEqualTo("/api/qa/{qaId}");
	}

	@Test
	void loggablePathTrimsUnmatchedPaths() {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/qa/01JABCDEF/feedback");

		assertThat(RequestIdFilter.loggablePath(request, "/api/qa/01JABCDEF/feedback")).isEqualTo("/api/qa/**");
		assertThat(RequestIdFilter.loggablePath(request, "/mcp")).isEqualTo("/mcp");
		assertThat(RequestIdFilter.loggablePath(request, "/api/qa")).isEqualTo("/api/qa");
	}

	@Test
	void loggablePathIgnoresStaticResourceCatchAll() {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/nope/abc/def");
		request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/**");

		assertThat(RequestIdFilter.loggablePath(request, "/nope/abc/def")).isEqualTo("/nope/abc/**");
	}

	private MockHttpServletResponse run(MockHttpServletRequest request, Seen seen) throws Exception {
		MockHttpServletResponse response = new MockHttpServletResponse();
		MockFilterChain chain = new MockFilterChain(new HttpServlet() {
			@Override
			protected void service(jakarta.servlet.http.HttpServletRequest req,
					jakarta.servlet.http.HttpServletResponse res) {
				seen.requestId.set(MDC.get(RequestIdFilter.MDC_KEY));
				seen.clientRequestId.set(MDC.get(RequestIdFilter.CLIENT_MDC_KEY));
			}
		});
		filter.doFilter(request, response, chain);
		return response;
	}

	private static final class Seen {

		final AtomicReference<String> requestId = new AtomicReference<>();
		final AtomicReference<String> clientRequestId = new AtomicReference<>();

	}

}
