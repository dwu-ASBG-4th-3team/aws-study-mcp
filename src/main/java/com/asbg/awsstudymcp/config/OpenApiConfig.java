package com.asbg.awsstudymcp.config;

import org.springframework.context.annotation.Configuration;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.servers.Server;

// Swagger UI에 표시하는 API 문서 정보
// CloudFront가 Host를 내부 ALB 주소로 바꿔 보내므로, servers를 지정하지 않으면 문서에 내부 주소가 노출된다.
// 상대 경로(/)를 쓰면 문서를 연 주소를 기준으로 요청한다.
@Configuration
@OpenAPIDefinition(info = @Info(title = "AWS Study MCP API", version = "v0"), servers = @Server(url = "/"))
public class OpenApiConfig {
}
