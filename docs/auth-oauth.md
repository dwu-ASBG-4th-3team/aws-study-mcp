# OAuth 인증 API 상세 명세서

- 프로젝트: CLF Note (AWS Study MCP)
- 담당: ② 인증·보안 / 김서영
- 작성일: 2026-12-04
- 상태: 서버 구현 `dev` 병합 및 CI 통과, 실제 배포·통합 검증 대기

## 1. 목적 및 인증 방식
Amazon Cognito User Pool이 사용자 로그인과 토큰 발급을 담당한다. 이 서버는 `local` 이외의 환경에서 공개 경로를 제외한 MCP·REST 등의 HTTP 요청에 담긴 Access Token을 검증한다. 검증된 `sub`를 사용자 식별자로 사용하여 현재 구현된 Q&A 기록에 접근한다.

- OAuth 2.0 Authorization Code Grant + PKCE(S256): Cognito와 클라이언트의 로그인 흐름이며, 이 서버는 코드 교환을 구현하지 않는다.
- 테스트 요청 Scope: `openid`, `email` (실제 App Client 허용 범위 재확인). 서버는 현재 `scope`를 검증하지 않는다.
- 대상: Claude MCP 클라이언트 및 인증이 필요한 REST API
- 리전: 기본 issuer 설정은 서울(`ap-northeast-2`)의 `ap-northeast-2_7ivw5PWWi` User Pool을 가리킨다. 배포 리소스와 일치하는지 확인한다.
- App Client ID: 비로컬 환경에서 `COGNITO_CLIENT_ID`가 필요하다. 실제 ECS 설정 여부는 별도로 확인한다.
- Cognito 도메인, Callback URL, 토큰 유효기간: 실제 콘솔 설정값 확인 후 기입
- Client Secret, 토큰, 비밀번호는 문서 및 로그에 기록하지 않는다.

## 2. 인증 흐름
1. MCP 클라이언트가 보호 대상 /mcp에 접근한다.
2. 인증 정보가 없으면 서버가 401 및 WWW-Authenticate 헤더로 메타데이터 위치를 안내한다.
3. 클라이언트는 서버의 보호 리소스 메타데이터와 Cognito의 OIDC 메타데이터를 조회한다.
4. Cognito 로그인 화면에서 사용자 인증을 수행한다. 클라이언트는 state와 PKCE challenge를 사용한다.
5. 등록된 Callback URL로 authorization code를 수신하고 code_verifier로 토큰 교환을 수행한다.
6. 발급된 Access Token을 Authorization: Bearer 헤더에 담아 MCP 또는 보호 대상 REST API를 호출한다.
7. 서버는 JWT를 검증한 뒤 `sub`를 요청 속성에 저장한다. Q&A 도구와 REST API는 이 값을 사용해 사용자별 데이터 파티션을 조회·변경한다.

4~5단계의 로그인과 토큰 교환은 클라이언트 및 Cognito의 동작이다. 이 저장소가 구현한 부분은 메타데이터 응답, Bearer 인증 안내, 토큰 검증, 검증된 사용자 ID 전달이다.

## 3. 엔드포인트 명세
| Method | Endpoint | 용도 | 기대 응답 |
|---|---|---|---|
| GET | https://d2wpgxbf6jk67.cloudfront.net/.well-known/oauth-protected-resource/mcp | 보호 리소스 메타데이터 | 200 JSON (공개) |
| GET | {Cognito Domain}/oauth2/authorize | 로그인 및 인증 코드 발급 | 등록 Callback URL로 리다이렉트 |
| POST | {Cognito Domain}/oauth2/token | 인증 코드 교환 및 토큰 갱신 | 200 JSON |
| GET | {Issuer URI}/.well-known/openid-configuration | 인증 서버 OIDC 메타데이터 | 200 JSON |
| GET | {Issuer URI}/.well-known/jwks.json | JWT 공개 검증키 조회 | 200 JSON |
| POST | https://d2wpgxbf6jk67.cloudfront.net/mcp | 인증된 MCP 요청 | 인증 성공 및 정상 MCP 요청 시 처리 |
| API별 정의 참조 | `/api/qa`, `/api/qa/{qaId}`, `/api/qa/{qaId}/feedback` | 현재 구현된 Q&A REST API | 인증 후 사용자별 기록 처리 |

비로컬 환경에서 인증 없이 접근할 수 있는 경로는 위 보호 리소스 메타데이터와 `/api/health`, `/api/health/liveness`, `/api/health/readiness`다. 다른 경로에는 Bearer 검증 필터가 적용된다. `local` 프로필에는 이 필터와 Cognito 검증기가 등록되지 않는다.

### 메타데이터 응답 예시 (실제 배포 후 확인)
```json
{
  "resource": "https://d2wpgxbf6jk67.cloudfront.net/mcp",
  "authorization_servers": ["https://cognito-idp.ap-northeast-2.amazonaws.com/ap-northeast-2_7ivw5PWWi"]
}
```
인증 없는 MCP 요청의 기대 응답 헤더:
```
HTTP/1.1 401 Unauthorized
WWW-Authenticate: Bearer resource_metadata="https://d2wpgxbf6jk67.cloudfront.net/.well-known/oauth-protected-resource/mcp"
```
위 URL과 issuer는 `application.yml`의 기본값이다. 배포 환경의 `MCP_PUBLIC_URL`, `COGNITO_ISSUER_URI`가 다르면 실제 응답도 달라진다. 메타데이터의 두 필드와 401 헤더 형식은 현재 구현 코드와 일치하며, 공개 URL에서의 응답은 배포 후 확인한다. REST API에서 토큰이 없거나 잘못되면 401과 `WWW-Authenticate: Bearer` 및 JSON 오류 본문을 반환한다. JWKS 조회 장애는 503으로 처리한다.

### Cognito 토큰 교환 요청

Content-Type: application/x-www-form-urlencoded
필수 항목: `grant_type=authorization_code`, `client_id`, `code`, `redirect_uri`, `code_verifier`. Confidential Client의 경우 설정된 클라이언트 인증 방식 추가 적용.
응답 항목: access_token, id_token, refresh_token(발급 조건에 따름), token_type, expires_in.
MCP 및 REST API에는 ID Token이 아닌 Access Token을 전달한다.

## 4. JWT 검증 정책
| 항목 | 기준 |
|---|---|
| 서명 | Cognito JWKS를 사용한 서명 검증 |
| iss | 설정한 Cognito User Pool issuer 일치 |
| exp | `exp` 존재 및 만료되지 않은 토큰 |
| token_use | access |
| client_id | COGNITO_CLIENT_ID 일치 |
| sub | 비어 있지 않고 설정된 `client_id`와 다른 값. 별도의 사용자 존재 조회는 하지 않음 |
| scope / 리소스 audience | MCP 호환성 및 API별 권한 요구사항에 따라 별도 확인; 현재 구현 완료로 간주하지 않음 |

관련 구현: `CognitoJwtConfig`, `CognitoAccessTokenVerifier`, `BearerAuthFilter`, [auth-jwt.md](auth-jwt.md), PR #23 및 #24. 디코더가 서명·issuer·만료 시각을 확인하고, 검증기가 `token_use`, `client_id`, `sub`를 추가로 확인한다. Access Token의 `client_id` 검증만으로 리소스 audience 제한을 대체할 수 없으므로 실제 MCP 호환성과 대상 리소스 검증 방식은 추가 확인한다.

## 5. 인증·인가 정책
- 현재 구현된 Q&A REST API의 목록·상세·평가·삭제와 MCP의 `save_qa`·`rate_answer`·`delete_qa`는 검증된 `sub`를 `userId`로 사용한다. Q&A 저장·조회 키도 사용자별로 분리된다.
- REST API는 요청 본문의 `userId`를 권한 판단에 사용하지 않는다. 타 사용자의 `qaId`로 상세 조회·평가·삭제하면 해당 사용자의 파티션에서 찾지 못해 404가 반환된다.
- 세션·메시지 항목 모델은 있지만, 세션·메시지용 API와 상위 세션 소유권 검사는 현재 구현되어 있지 않다. 신규 사용자 데이터 API에도 같은 기준을 적용하려면 별도 구현·검증이 필요하다.
- 인증 정보가 없거나 JWT가 잘못되면 401, JWKS 조회 장애는 503이다. WAF 차단 403은 서버의 인증 결과와 별개이며 실제 규칙은 배포 환경에서 확인한다.

## 6. 배포 환경 및 진행 상태 (2026-12-04)
| 항목 | 상태 |
|---|---|
| Cognito 로그인 및 테스트 사용자 A/B 토큰 발급 | 제공된 문서의 Postman 확인 기록. 이번 코드 검토에서는 재검증하지 않음 |
| JWT 및 OAuth 메타데이터 구현 | PR #23·#24 `dev` 병합 및 CI 통과 확인 |
| ECS `COGNITO_CLIENT_ID` 설정 | `clfqa-dev-mcp:3` 반영 보고. AWS 설정 직접 확인 대기 |
| CloudFront `/mcp` | `CachingDisabled` 및 `Authorization` 전달 설정 보고. AWS 설정 직접 확인 및 유효한 토큰으로 종단 간 검증 대기 |
| 실제 ECS 배포 | [2026-12-04 수동 CD 실행](https://github.com/dwu-ASBG-4th-3team/aws-study-mcp/actions/runs/47238401431)에서 `configure-aws-credentials` 단계 실패. 신뢰 관계 등 세부 원인 확인 대기 |
| 공개 메타데이터 | 2026-12-04 공개 URL 조회 시 404. 배포 후 200 확인 필요 |
| Gemini Secret 접근 | 제공된 문서에서 IAM 권한 제한으로 설정 대기 보고 (OAuth와 별도) |
| WAF 예외 및 MCP 연동 | 최종 검증 대기 |

## 7. 배포 후 검증 계획
| ID | 테스트 | 기대 결과 | 상태 |
|---|---|---|---|
| AUTH-T01 | 공개 메타데이터 GET | 200 및 올바른 resource, authorization_servers | 대기 |
| AUTH-T02 | 토큰 없이 /mcp 호출 | 401 및 WWW-Authenticate | 대기 |
| AUTH-T03 | 정상 사용자 A Access Token | 정상 MCP 요청 처리 | 대기 |
| AUTH-T04 | 만료 또는 서명 변조 토큰 | 401 | 대기 |
| AUTH-T05 | 다른 issuer/client_id 또는 ID Token | 401 | 대기 |
| AUTH-T06 | Claude 실제 OAuth 로그인 및 도구 호출 | 정상 로그인 및 호출 | 대기 |
| AUTH-T07 | 사용자 A가 자신의 데이터 접근 | 허용 | 대기 |
| AUTH-T08 | 사용자 A가 테스트 사용자 B의 `qaId`로 조회·평가·삭제 시도 | 404 및 B 데이터 변경 없음 | 대기 |
| AUTH-T09 | WAF 예외 및 나머지 보안 규칙 검증 | 정상 요청 허용, 정책 위반 요청 차단 | 대기 |

※ 사용자 격리 테스트는 테스트 계정과 테스트 데이터로만 진행한다. 정상 MCP 호출은 initialize 및 프로토콜 요구 헤더를 포함한다.

## 8. 참고
- AWS Cognito Authorization Endpoint: https://docs.aws.amazon.com/cognito/latest/developerguide/authorization-endpoint.html
- AWS Cognito Token Endpoint: https://docs.aws.amazon.com/cognito/latest/developerguide/token-endpoint.html
- AWS Cognito PKCE: https://docs.aws.amazon.com/cognito/latest/developerguide/using-pkce-in-authorization-code.html
- RFC 9728: https://www.rfc-editor.org/rfc/rfc9728.html
- 팀 저장소: https://github.com/dwu-ASBG-4th-3team/aws-study-mcp
