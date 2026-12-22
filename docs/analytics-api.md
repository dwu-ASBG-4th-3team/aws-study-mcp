# Gate A 학습 분석 API

## INT-006

ECS 환경 변수 `ANALYTICS_S3_BUCKET=clfqa-dev-analytics-asbg4`, `AWS_REGION=ap-northeast-2`를 사용한다.
SDK 기본 자격 증명 체인을 사용하며 태스크 역할에 결과 경로의 GetObject 권한이 필요하다.
버킷 미설정 시 조회는 ANALYTICS_001로 실패한다.
미존재 객체가 403으로 반환되는 정책이라면 미생성으로 표시할 수 없으므로 배포 시 권한을 확인한다.

두 API 모두 Bearer 액세스 토큰을 검증한 뒤 CurrentUserProvider의 sub로만
`results/users/{sub}/latest.json`을 읽는다. 사용자 ID 요청 인자는 지원하지 않는다.
요청 중 Export, Athena, 재집계 배치를 실행하지 않는다. 분석 시각 이후 변경은 다음 성공 배치에 반영된다.
[ERD 4.4](erd-spec.md)의 단건 QA 삭제 및 세션 삭제 정책을 따른다.
전체 삭제와 dataGeneration 검사는 현재 ERD와 입력 계약에 정의되어 있지 않다.

S3 조회와 재시도 대기는 총 5초 이내로 제한한다. SDK 자체 재시도를 끄고
429, 호출 제한 및 일시적 500/502/503/504에만 지연 후 최초 포함 최대 3회 호출한다.
404 NoSuchKey만 `analysisAvailable=false, analysisData=null`이다.
성공 시 `analysisAvailable=true`이고 analysisData는 아래 JSON에 해당한다.

### 저장 JSON

모든 키가 필수이며 ? 표시만 명시적 null을 허용한다. 수량은 정수, 비율과 점수는 숫자다.
시각은 UTC ISO 8601 문자열이며 snapshotAt은 analyzedAt보다 늦을 수 없다.
userId는 인증된 sub와 일치해야 한다.

- 최상위 문자열은 userId, snapshotAt, analyzedAt이고 정수는 totalQuestions, recentQuestions이다.
- domainStats[]에는 domain, questionCount, questionRatio?, ratedCount, understoodCount, confusedCount,
  wrongCount, understoodRate?, confusionRate, wrongRate?, feedbackRate?, taggedQuestionCount, repeatCount,
  repeatRate?, recentQuestionCount, recentQuestionRatio?, reviewScore?, reviewPriority?가 들어간다.
  우선순위는 HIGH, MEDIUM, LOW, INSUFFICIENT_DATA 중 하나이며 UNCLASSIFIED는 null이다.
- weakTopics[]에는 domain, primaryTag, questionCount, confusedCount, confusionRate, repeatCount가 들어간다.
- nextReviewItems[]에는 qaId, question, domain, primaryTag?, reason(CONFUSED 또는 WEAK_TOPIC)이 들어간다.
- repeatedTopics[]에는 domain, primaryTag, questionCount, repeatCount, lastQuestionAt(UTC)이 들어간다.

## REST-006 · GET /api/analytics/summary

저장된 도메인 통계(기록이 있으면 UNCLASSIFIED 포함), 약점과 복습 항목 각각 앞 5개를 반환한다.
정상 0건은 available 상태이며 CONCEPTS, SECURITY, TECH, BILLING의 수량과 confusionRate는 0,
나머지 비율과 점수는 null, reviewPriority는 INSUFFICIENT_DATA이다.
userId, snapshotAt, repeatedTopics는 노출하지 않는다.

미생성 응답 예시 (HTTP 200)

```json
{
  "isSuccess": true, "code": "COMMON_200", "message": "아직 생성된 학습 분석 결과가 없습니다.",
  "result": {
    "analysisAvailable": false, "analyzedAt": null, "totalQuestions": null, "recentQuestions": null,
    "domainStats": [], "weakTopics": [], "nextReviewItems": []
  }
}
```

## REST-007 · GET /api/analytics/repeated-questions?domain=SECURITY

domain은 네 기본 도메인 또는 UNCLASSIFIED이다. 생략하면 전체를 조회하고 응답 domain은 null이다.
선택 범위의 domainStats에서 repeatCount 합계를 taggedQuestionCount 합계로 나누고
100을 곱한 뒤 소수 둘째 자리까지 HALF_UP 반올림한다. 분모 0이면 null이다.
저장 순서(repeatCount DESC, lastQuestionAt DESC, domain ASC, primaryTag ASC)를 유지하며
페이지네이션과 개수 제한 없이 필터링한다. 정상 결과에 해당 도메인이 없으면 수량 0, 빈 목록을 반환한다.

정상 응답 예시 (HTTP 200)

```json
{
  "isSuccess": true, "code": "COMMON_200", "message": "요청에 성공했습니다.",
  "result": {
    "analysisAvailable": true, "analyzedAt": "2026-12-03T00:00:00Z", "domain": "SECURITY",
    "taggedQuestionCount": 3, "totalRepeatCount": 1, "repeatRate": 33.33,
    "repeatedTopics": [
      {"domain":"SECURITY","primaryTag":"IAM","questionCount":2,"repeatCount":1,"lastQuestionAt":"2026-12-01T00:00:00Z"}
    ]
  }
}
```

미생성도 REST-006과 같은 200 코드 및 메시지를 사용한다. analysisAvailable은 false,
domain은 요청값 유지, analyzedAt 및 수치는 null, repeatedTopics는 빈 배열이다.

## 공통 실패 응답

isSuccess는 false이고 result는 null이다. 인증 토큰이나 분석 본문은 로그에 남기지 않는다.

| HTTP | 코드 | 원인 |
|---|---|---|
|400|COMMON_400|빈 domain 또는 잘못된 도메인|
|401|COMMON_401|인증 실패|
|500|ANALYTICS_001|S3 접근 거부, 버킷 또는 서버 설정 오류|
|500|ANALYTICS_002|저장 JSON 계약 위반, 사용자 불일치|
|503|ANALYTICS_003|일시적 오류 또는 호출 제한 재시도 소진|
|504|ANALYTICS_004|조회 제한 시간 초과|

## Gate A2 실제 배포 환경 검증

2026-12-18 KST에 Postman으로 Cognito OAuth 2.0 Access Token을 사용해 배포된 API를 호출했다.
권한 수정 후 최종 **12건 모두 통과**했다. INT-006을 통한 실제 S3 조회와 REST-006·007의 미생성, 정상 분석, 정상 0건 응답을 확인했다.

| 항목 | 검증 환경 |
|---|---|
| AWS 리전 | `ap-northeast-2` |
| API Base URL | `https://d2wpgxbf6jk67.cloudfront.net` |
| ECS Cluster / Service | `clfqa-dev-cluster` / `clfqa-dev-mcp` |
| 검증 당시 Task Definition | `clfqa-dev-mcp:17` |
| ECS Task Role | `clfqa-dev-mcp-task-role` |
| S3 버킷 | `clfqa-dev-analytics-asbg4` |
| 객체 키 | `results/users/{userId}/latest.json` |

### 최초 오류와 권한 조치

최초 REST-006 호출은 HTTP 500, `ANALYTICS_001`로 실패했다. 인증·보안 담당자가 ECS Task Role을 점검한 결과,
분석 결과 객체를 읽는 `s3:GetObject`는 이미 있었으나 객체 미존재와 접근 거부를 구분하는 데 필요한 분석 버킷의
`s3:ListBucket`이 누락되어 있었다. 담당자가 해당 권한을 추가하고 AWS에서 두 권한을 다시 확인했다.
API 코드 수정이나 ECS 재배포 없이 미생성 조회와 정상 결과 조회가 성공했다.

객체가 없을 때 REST API가 정상적인 미생성 응답을 반환하는 것을 확인했다. S3 내부 HTTP 404 응답은 직접 수집하지 않았다.

### 권한 수정 후 Postman 측정 결과

최초 오류는 아래 최종 12건에 포함하지 않았다. 응답 시간은 각 요청에서 한 번씩 측정한 값이며 평균 성능이나 부하 테스트 결과로 해석하지 않는다.

| 테스트 | HTTP 상태 | 응답 시간 | 결과 |
|---|---:|---:|---|
| REST-006 미생성 | 200 | 802ms | PASS |
| REST-007 미생성 전체 | 200 | 199ms | PASS |
| REST-007 미생성 SECURITY | 200 | 80ms | PASS |
| REST-007 잘못된 도메인 | 400 | 35ms | PASS |
| REST-006 정상 분석 | 200 | 638ms | PASS |
| REST-007 정상 분석 전체 | 200 | 279ms | PASS |
| REST-007 정상 분석 SECURITY | 200 | 105ms | PASS |
| REST-006 정상 0건 | 200 | 510ms | PASS |
| REST-007 정상 0건 전체 | 200 | 129ms | PASS |
| REST-007 정상 0건 SECURITY | 200 | 120ms | PASS |
| REST-006 임시 객체 삭제 후 미생성 | 200 | 203ms | PASS |
| REST-007 임시 객체 삭제 후 미생성 | 200 | 85ms | PASS |

### 상태별 응답 확인

**미생성** 요청은 HTTP 200, `COMMON_200`으로 응답했다. `analysisAvailable=false`, `analyzedAt`과 집계 수치는
`null`, 결과 배열은 `[]`였다. REST-007에서 SECURITY를 요청하면 응답의 `domain`도 SECURITY로 유지됐다.

**정상 분석**과 **정상 0건**은 각각 `test-analytics-01`, `test-analytics-empty` fixture를 복사한 뒤
최상위 `userId`만 Cognito 테스트 계정의 sub로 변경한 임시 JSON으로 검증했다. 두 경우 모두 `analysisAvailable=true`였다.

| REST-006 필드 | 정상 분석 | 정상 0건 |
|---|---:|---:|
| totalQuestions | 15 | 0 |
| recentQuestions | 0 | 0 |
| domainStats | 5개 | 기본 CLF 4개 |
| weakTopics | 2개 | `[]` |
| nextReviewItems | 4개 | `[]` |

정상 분석에서 도메인별 집계, 복습 점수와 우선순위, 추천 질문 정렬을 확인했다.
정상 0건에서는 네 도메인 모두 `reviewPriority=INSUFFICIENT_DATA`, `reviewScore=null`, `confusionRate=0`이었다.
분모가 없는 기타 비율은 `null`이었다.

| REST-007 조회 범위 | taggedQuestionCount | totalRepeatCount | repeatRate | repeatedTopics |
|---|---:|---:|---:|---|
| 정상 분석 전체 | 7 | 3 | 42.86 | SECURITY의 `iam`, TECH의 `s3` |
| 정상 분석 SECURITY | 3 | 2 | 66.67 | `iam`만 반환, TECH의 `s3` 제외 |
| 정상 0건 전체 및 SECURITY | 0 | 0 | `null` | `[]` |

**잘못된 도메인** 요청은 예상한 HTTP 400, `COMMON_400`, `isSuccess=false`, `result=null`을 반환해 통과했다.

### 임시 데이터 정리와 후속 검증

검증 후 테스트 계정 전용 S3 임시 객체만 삭제했다. 두 API를 다시 호출해 모두 HTTP 200과
`analysisAvailable=false`로 복귀한 것을 확인했다. 원본 fixture와 Cognito 테스트 계정은 유지했다.

- Gate A2에서는 수동으로 준비한 JSON을 조회했다. 아래 자동 게시 검증과 웹 대시보드의 브라우저 연동 검증은 별개다. 브라우저 연동은 확인 중이다.
- 실제 배포 환경에서 권한 오류, 서비스 장애, 타임아웃을 강제로 재현하는 테스트는 수행하지 않았다.

## 12월 22일 자동 게시 결과 조회

이 결과는 [WEB_ANSWER 입력 호환성 보완](analytics-pipeline.md#web_answer-입력-호환성) 전 운영 배치에서 확인했다. 당시 Export에 마커가 없었다. 같은 날 오후 배포한 Result는 REST 응답·JSON 계약을 유지한다. 실제 마커 포함 배치와 웹 대시보드 연동은 별도 검증 대상이다.

2026-12-22 실제 Cognito 인증과 배포된 CloudFront 경로를 이용한 담당자 Postman 기록이다. 마지막 QA 삭제 후 [정기 배치](analytics-pipeline.md)가 갱신한 S3 JSON과 세 응답의 analyzedAt이 모두 `2026-12-21T18:06:18.987Z`(22일 03:06:18.987 KST)로 일치했다. 세 요청 모두 HTTP 200, analysisAvailable=true였다. 응답 시간은 요청별 단일 측정값이며 평균이나 성능 보장 수치로 사용하지 않는다.

|GET 요청|시간|응답 확인|
|---|---:|---|
|/api/analytics/summary|600ms|isSuccess=true, COMMON_200, totalQuestions=0, recentQuestions=0, 기본 CLF 도메인 4개|
|/api/analytics/repeated-questions|105ms|domain=null, taggedQuestionCount=0, totalRepeatCount=0, repeatRate=null, repeatedTopics=[]|
|/api/analytics/repeated-questions?domain=SECURITY|86ms|domain=SECURITY, taggedQuestionCount=0, totalRepeatCount=0, repeatRate=null, repeatedTopics=[]|

요약의 모든 도메인에서 questionCount와 confusionRate는 0, 분모가 없는 기타 비율과 reviewScore는 null, reviewPriority는 INSUFFICIENT_DATA였다. weakTopics와 nextReviewItems는 빈 배열이었다. 기존 미생성 응답은 analysisAvailable=false, analyzedAt과 집계 수치는 null이며 결과 배열은 비어 있다. 정상 0건은 분석 시각과 집계값 0을 유지한다.
