# MCP OAuth 메타데이터 (AUTH-003)

운영 환경에 다음 값을 설정한다. `MCP_PUBLIC_URL`은 Claude에 등록한 공개 URL과 정확히 같아야 한다.

```text
MCP_PUBLIC_URL=https://<팀 공개 도메인>/mcp
COGNITO_ISSUER_URI=https://cognito-idp.<리전>.amazonaws.com/<User Pool ID>
COGNITO_CLIENT_ID=<User Pool 앱 클라이언트 ID>
```

`GET /.well-known/oauth-protected-resource/mcp`는 인증 없이 다음 JSON을 반환한다.

```json
{
  "resource": "https://<팀 공개 도메인>/mcp",
  "authorization_servers": ["https://cognito-idp.<리전>.amazonaws.com/<User Pool ID>"]
}
```

`/mcp`에 토큰이 없거나 유효하지 않으면 HTTP 401과 다음 헤더를 반환한다.

```text
WWW-Authenticate: Bearer resource_metadata="https://<팀 공개 도메인>/.well-known/oauth-protected-resource/mcp"
```

CloudFront에서 `/.well-known/oauth-protected-resource/mcp`를 백엔드로 전달하고 공개 접근을 허용해야 한다. `/mcp` 요청의 `Authorization` 헤더도 백엔드에 전달해야 한다.

Cognito Issuer의 OIDC discovery 문서는 `<COGNITO_ISSUER_URI>/.well-known/openid-configuration`에 있다. 이 문서의 `authorization_endpoint`가 Cognito User Pool 도메인의 `/oauth2/authorize`인지 확인한다.

```sh
curl -fsS "$COGNITO_ISSUER_URI/.well-known/openid-configuration" | jq -r '.authorization_endpoint'
```
