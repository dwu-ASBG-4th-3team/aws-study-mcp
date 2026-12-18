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
