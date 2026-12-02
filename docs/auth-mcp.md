# MCP OAuth 메타데이터 (AUTH-003)

다음 공개 URL과 Issuer는 `application.yml`의 기본값이다. 배포 환경이 다르면 환경 변수로 덮어쓴다. `MCP_PUBLIC_URL`은 Claude에 등록한 공개 URL과 정확히 같아야 한다. `COGNITO_CLIENT_ID`는 별도로 설정해야 한다.

```text
MCP_PUBLIC_URL=https://d2wpgxbf6jk67.cloudfront.net/mcp
COGNITO_ISSUER_URI=https://cognito-idp.ap-northeast-2.amazonaws.com/ap-northeast-2_7ivw5PWWi
COGNITO_CLIENT_ID=<User Pool 앱 클라이언트 ID>
```

`GET /.well-known/oauth-protected-resource/mcp`는 인증 없이 다음 JSON을 반환한다.

```json
{
  "resource": "https://d2wpgxbf6jk67.cloudfront.net/mcp",
  "authorization_servers": ["https://cognito-idp.ap-northeast-2.amazonaws.com/ap-northeast-2_7ivw5PWWi"]
}
```

`/mcp`에 토큰이 없거나 유효하지 않으면 HTTP 401과 다음 헤더를 반환한다.

```text
WWW-Authenticate: Bearer resource_metadata="https://d2wpgxbf6jk67.cloudfront.net/.well-known/oauth-protected-resource/mcp"
```

CloudFront에서 `/.well-known/oauth-protected-resource/mcp`를 백엔드로 전달하고 공개 접근을 허용해야 한다. `/mcp` 요청의 `Authorization` 헤더도 백엔드에 전달해야 한다. 2026-11-29에 공개 메타데이터 경로를 조회한 결과 HTTP 403과 `server: AmazonS3`가 반환되어, 현재 이 경로는 백엔드 메타데이터 응답에 도달하지 못한다.

Cognito Issuer의 OIDC discovery 문서는 `<COGNITO_ISSUER_URI>/.well-known/openid-configuration`에 있다. 2026-11-29에 공개 문서를 직접 조회해 다음 값을 확인했다.

```text
issuer=https://cognito-idp.ap-northeast-2.amazonaws.com/ap-northeast-2_7ivw5PWWi
authorization_endpoint=https://ap-northeast-27ivw5pwwi.auth.ap-northeast-2.amazoncognito.com/oauth2/authorize
```

```sh
curl -fsS "$COGNITO_ISSUER_URI/.well-known/openid-configuration" | jq -r '.authorization_endpoint'
```
