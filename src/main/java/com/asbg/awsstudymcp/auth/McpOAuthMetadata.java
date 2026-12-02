package com.asbg.awsstudymcp.auth;

import java.net.URI;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("!local")
public class McpOAuthMetadata {

	public static final String PATH = "/.well-known/oauth-protected-resource/mcp";

	private final String resource;
	private final String authorizationServer;
	private final String metadataUrl;

	public McpOAuthMetadata(@Value("${app.auth.mcp.public-url}") String publicUrl,
			CognitoJwtProperties cognito) {
		URI resourceUri = httpsUri(publicUrl, "MCP_PUBLIC_URL");
		if (!"/mcp".equals(resourceUri.getPath())) {
			throw new IllegalArgumentException("MCP_PUBLIC_URL must end with /mcp");
		}
		this.resource = resourceUri.toString();
		this.metadataUrl = resourceUri.resolve(PATH).toString();
		String issuer = cognito.issuerUri().replaceAll("/+$", "");
		this.authorizationServer = httpsUri(issuer, "COGNITO_ISSUER_URI").toString();
	}

	private static URI httpsUri(String value, String name) {
		try {
			URI uri = URI.create(value);
			if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
					|| uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
				throw new IllegalArgumentException(name + " must be an HTTPS URL without query or fragment");
			}
			return uri;
		}
		catch (IllegalArgumentException e) {
			throw new IllegalArgumentException(name + " must be a valid HTTPS URL", e);
		}
	}

	public String resource() {
		return resource;
	}

	public String authorizationServer() {
		return authorizationServer;
	}

	public String metadataUrl() {
		return metadataUrl;
	}

}
