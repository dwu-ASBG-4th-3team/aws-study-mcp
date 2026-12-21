package com.asbg.awsstudymcp.mcp;

import org.springframework.boot.jackson.JacksonComponent;

import io.modelcontextprotocol.spec.McpError;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;

// Spring AI MCP transport가 McpError 예외 자체를 HTTP 응답으로 보내는 경우를 제한한다.
@JacksonComponent
public class McpErrorJacksonComponent {

	public static class Serializer extends ValueSerializer<McpError> {

		@Override
		public void serialize(McpError value, JsonGenerator generator, SerializationContext context) {
			var error = value.getJsonRpcError();
			int code = error == null || error.code() == null ? -32603 : error.code();
			String message = switch (code) {
				case -32700 -> "Parse error";
				case -32600 -> "Invalid request";
				case -32601 -> "Method not found";
				case -32602 -> "Invalid params";
				case -32603 -> "Internal error";
				default -> "MCP request failed";
			};

			generator.writeStartObject();
			generator.writeStringProperty("jsonrpc", "2.0");
			generator.writeNullProperty("id");
			generator.writeName("error").writeStartObject();
			generator.writeNumberProperty("code", code);
			generator.writeStringProperty("message", message);
			generator.writeEndObject();
			generator.writeEndObject();
		}

	}

}
