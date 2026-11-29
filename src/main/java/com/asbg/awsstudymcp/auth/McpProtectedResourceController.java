package com.asbg.awsstudymcp.auth;

import java.util.List;
import java.util.Map;

import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("!local")
public class McpProtectedResourceController {

	private final McpOAuthMetadata metadata;

	public McpProtectedResourceController(McpOAuthMetadata metadata) {
		this.metadata = metadata;
	}

	@GetMapping(path = McpOAuthMetadata.PATH, produces = MediaType.APPLICATION_JSON_VALUE)
	public Map<String, Object> metadata() {
		return Map.of("resource", metadata.resource(),
				"authorization_servers", List.of(metadata.authorizationServer()));
	}

}
