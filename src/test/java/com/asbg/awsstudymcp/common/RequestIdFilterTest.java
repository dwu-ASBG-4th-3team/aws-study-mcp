package com.asbg.awsstudymcp.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import jakarta.servlet.http.HttpServlet;

class RequestIdFilterTest {

	private final RequestIdFilter filter = new RequestIdFilter();

	@Test
	void generatesRequestIdWhenHeaderIsMissing() throws Exception {
		AtomicReference<String> seen = new AtomicReference<>();
		MockHttpServletResponse response = run(new MockHttpServletRequest("POST", "/mcp"), seen);

		assertThat(seen.get()).matches("[0-9a-f-]{36}");
		assertThat(response.getHeader(RequestIdFilter.HEADER)).isEqualTo(seen.get());
		assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isNull();
	}

	@Test
	void keepsValidIncomingRequestId() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/qa");
		request.addHeader(RequestIdFilter.HEADER, "client-123.abc_def");
		AtomicReference<String> seen = new AtomicReference<>();

		MockHttpServletResponse response = run(request, seen);

		assertThat(seen.get()).isEqualTo("client-123.abc_def");
		assertThat(response.getHeader(RequestIdFilter.HEADER)).isEqualTo("client-123.abc_def");
	}

	@Test
	void replacesUnsafeIncomingRequestId() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/qa");
		request.addHeader(RequestIdFilter.HEADER, "bad id\n{\"forged\":true}");
		AtomicReference<String> seen = new AtomicReference<>();

		run(request, seen);

		assertThat(seen.get()).matches("[0-9a-f-]{36}");
	}

	@Test
	void clearsMdcEvenWhenChainFails() {
		MockFilterChain failing = new MockFilterChain(new HttpServlet() {
			@Override
			protected void service(jakarta.servlet.http.HttpServletRequest req,
					jakarta.servlet.http.HttpServletResponse res) {
				throw new IllegalStateException("boom");
			}
		});

		try {
			filter.doFilter(new MockHttpServletRequest("POST", "/mcp"), new MockHttpServletResponse(), failing);
		}
		catch (Exception expected) {
			// 예외는 그대로 전파되고 MDC만 정리되면 된다.
		}

		assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isNull();
	}

	private MockHttpServletResponse run(MockHttpServletRequest request, AtomicReference<String> seen)
			throws Exception {
		MockHttpServletResponse response = new MockHttpServletResponse();
		MockFilterChain chain = new MockFilterChain(new HttpServlet() {
			@Override
			protected void service(jakarta.servlet.http.HttpServletRequest req,
					jakarta.servlet.http.HttpServletResponse res) {
				seen.set(MDC.get(RequestIdFilter.MDC_KEY));
			}
		});
		filter.doFilter(request, response, chain);
		return response;
	}

}
