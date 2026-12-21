package com.asbg.awsstudymcp.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@ActiveProfiles("local")
class McpErrorSerializationTest {

	@Autowired
	WebApplicationContext context;
	@Autowired
	JsonMapper jsonMapper;

	private MockMvc mvc;

	@BeforeEach
	void setUp() {
		mvc = MockMvcBuilders.webAppContextSetup(context).build();
	}

	@Test
	void malformedMcpRequestDoesNotExposeExceptionInternals() throws Exception {
		String body = mvc.perform(post("/mcp")
				.contentType(MediaType.APPLICATION_JSON)
				.accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
				.content("{}"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.jsonrpc").value("2.0"))
			.andExpect(jsonPath("$.error.code").value(-32600))
			.andExpect(jsonPath("$.error.message").value("Invalid request"))
			.andReturn().getResponse().getContentAsString();

		assertThat(body).doesNotContain("stackTrace", "cause", "localizedMessage", "suppressed", "McpError.java");
	}

	@Test
	void internalMcpErrorDoesNotExposeOriginalMessageOrData() {
		var error = new McpError(new McpSchema.JSONRPCResponse.JSONRPCError(-32603,
				"Secret access failed: key=hidden", "internal details"));
		String body = jsonMapper.writeValueAsString(error);

		assertThat(body).contains("\"code\":-32603", "\"message\":\"Internal error\"")
			.doesNotContain("hidden", "internal details", "stackTrace", "cause");
	}

}
