# Cognito Access Token 검증

운영 환경에서 `COGNITO_ISSUER_URI`와 `COGNITO_CLIENT_ID`를 설정한다.

```text
COGNITO_ISSUER_URI=https://cognito-idp.ap-northeast-2.amazonaws.com/ap-northeast-2_XXXXXXXXX
COGNITO_CLIENT_ID=<사용자 풀 앱 클라이언트 ID>
```

`CognitoAccessTokenVerifier.extractSub(authorizationHeader)`에 요청의 `Authorization` 헤더 값 전체를 전달한다. 검증에 성공하면 사용자 `sub`를 반환한다. 토큰이 없거나 잘못되면 `ApiException(COMMON_401)`, JWKS 조회 장애가 발생하면 `ApiException(COMMON_503)`을 던진다.

```java
String userId = verifier.extractSub(request.getHeader(HttpHeaders.AUTHORIZATION));
```

검증 항목은 Cognito JWKS의 RS256 서명, 발급자(`iss`), 만료 시각(`exp`), `token_use=access`, 설정한 앱 클라이언트의 `client_id`, 비어 있지 않은 사용자 `sub`이다. 사용자 ID가 아닌 앱 클라이언트 ID를 `sub`로 담은 `client_credentials` 토큰도 거부한다.

MCP 요청은 보호 리소스 메타데이터의 `resource` URL이 Access Token의 `aud`에 포함되어야 한다. `aud`가 없거나 다른 리소스를 가리키면 401을 반환한다. 웹 REST API(`/api`)는 Cognito의 일반 사용자 로그인 토큰에 `aud`가 없을 수 있으므로 기존 검증 정책을 유지한다.

검증기는 `local` 이외의 프로필에서 빈으로 제공된다. `BearerAuthFilter`가 공개 메타데이터와 헬스체크 경로를 제외한 요청을 검증하고, 검증된 `sub`를 `CognitoCurrentUserProvider`가 MCP 도구와 REST API에 전달한다. `/api/health`, `/api/health/liveness`, `/api/health/readiness`는 인증 없이 접근할 수 있다.
