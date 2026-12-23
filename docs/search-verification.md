# 의미 검색·인덱싱 운영 검증 기록 (④)

> 담당: ④ 의미 검색 · 환경: dev (`ap-northeast-2`) · 검증일: 2026-12-20 ~ 2026-12-21
> 구현·설정 상세는 [indexing-lambda.md](indexing-lambda.md), [search-api.md](search-api.md), [indexing.md](indexing.md)를 따르고, 이 문서는 실제 환경에서 확인한 값과 결과만 모은다.

## 1. 최종 구성

| 항목 | 값 |
| --- | --- |
| 임베딩 모델 | `gemini-embedding-2`, 768차원 ([embedding.md](embedding.md)) |
| 벡터 저장소 | S3 Vectors 버킷 `clf-qa-vectors-dev`, 인덱스 `qa-index-gemini-v1` (cosine) |
| 원본 | DynamoDB `clfqa-dev-qa` (Source of Truth) |
| 인덱싱 큐 | SQS `clfqa-dev-indexing` (가시성 180초, `maxReceiveCount` 3) → DLQ `clfqa-dev-indexing-dlq` |
| 인덱싱 Lambda | `clfqa-dev-indexing`, Java 21 x86_64, 512MB, 30초, 역할 `clfqa-dev-indexing-lambda-role` |
| 이벤트 소스 매핑 | 배치 10, `ReportBatchItemFailures`, 최대 동시성 2 |
| 재처리 Lambda | `clfqa-dev-indexing-reprocess`, 512MB, 5분, 역할 `clfqa-dev-indexing-reprocess-lambda-role` |
| 스케줄 | `clfqa-dev-indexing-republish` 30분마다 `REPUBLISH`, `clfqa-dev-indexing-verify-vectors` 매일 13:00 KST `VERIFY_VECTORS` (역할 `clfqa-dev-indexing-scheduler-role`) |
| Gemini 키 | Secrets Manager `clfqa/dev/gemini-api-key` (일반 문자열. JSON으로 넣으면 Gemini 400) |
| 배포 버전 | ECS `4788239`(검증 당시 dev 최신), 인덱싱·재처리 Lambda `53f0cc3`(#70 반영, 12-21 재배포) |
| `SEARCH_MIN_SIMILARITY` | 현재 `0`. 평가 결과 `0.6` 제안 (5-3절) |

### 1-1. 알람

모두 결측은 `notBreaching`, ALARM·OK 전환 시 SNS `clfqa-dev-alerts`(이메일)로 통지한다.

| 알람 | 지표 | 조건 (5분) | 의미 |
| --- | --- | --- | --- |
| `clfqa-dev-indexing-dlq-messages` | SQS `ApproximateNumberOfMessagesVisible` (DLQ) | 최대 ≥ 1 | 3회 실패한 메시지가 있음 |
| `clfqa-dev-indexing-queue-age` | SQS `ApproximateAgeOfOldestMessage` | 최대 ≥ 900초 | 큐 적체 |
| `clfqa-dev-indexing-lambda-errors` | Lambda `Errors` (인덱싱) | 합계 ≥ 1 | 시간 초과·초기화 실패 등 |
| `clfqa-dev-indexing-reprocess-errors` | Lambda `Errors` (재처리) | 합계 ≥ 1 | 주기 재처리·점검 실패 |
| `clfqa-dev-indexing-message-failures` | 로그 지표 `ClfQa/Indexing IndexingMessageFailures` (`"인덱싱 메시지 실패"`) | 합계 ≥ 5 | 메시지 실패 급증 (Gemini 장애 등) |
| `clfqa-dev-indexing-retry-exhausted` | 로그 지표 `ClfQa/Indexing RetryExhausted` (`"자동 재처리 중단"`) | 합계 ≥ 1 | 재처리 5회 소진, 수동 확인 필요 |

## 2. 재처리·복구 방법

| 상황 | 조치 |
| --- | --- |
| `FAILED`, 발행 누락, 모델 불일치, 메타데이터 미반영 | 자동. 30분마다 `REPUBLISH`가 다시 발행한다 (QA당 최대 5회). 바로 돌리려면 아래 수동 실행 |
| 벡터 버전 불일치, QA 없는 벡터 | 자동. 매일 `VERIFY_VECTORS`가 다시 처리·삭제한다 |
| DLQ 알람 | 원인(권한·설정·키)을 고친 뒤 SQS 콘솔에서 DLQ 재드라이브. `REPUBLISH`가 어차피 다시 발행하므로 급하지 않다. 형식이 잘못된 메시지는 삭제한다 |
| `retry-exhausted` 알람 | 로그의 `qaId`로 `embeddingError`를 확인하고 원인을 고친 뒤, 해당 QA의 `embeddingAttempts`를 지우고 `REPUBLISH`를 수동 실행 |
| Gemini 키 교체 | 시크릿 값만 바꾼다. 인덱싱 Lambda는 콜드 스타트 때 읽으므로, 바로 반영하려면 함수 설정을 한 번 갱신한다. ECS는 새 태스크가 뜰 때 읽는다 |

수동 실행:

```bash
aws lambda invoke --function-name clfqa-dev-indexing-reprocess --cli-binary-format raw-in-base64-out \
  --payload '{"mode":"REPUBLISH"}' /tmp/out.json && cat /tmp/out.json      # 또는 {"mode":"VERIFY_VECTORS"}
```

## 3. 기능 검증 (Gate B)

배포 환경에서 테스트 계정(Cognito)으로 확인했다. 테스트 QA와 계정은 끝난 뒤 지웠다.

| 항목 | 방법 | 결과 |
| --- | --- | --- |
| 저장 이벤트 → 인덱싱 | 웹 기록 저장, MCP `save_qa`로 저장 | 30초 안에 `COMPLETED`, 벡터 생성 ✅ |
| 삭제 이벤트 → 벡터 삭제 | `DELETE /api/qa/{qaId}` 후 30초 | 벡터 없음, 검색 제외 ✅ |
| 경로별 인덱싱 | 전체 QA 출처별 집계 | `EXTERNAL_AI` 12, `INTERNAL_AI` 8, `USER` 3 모두 `COMPLETED`, 벡터 23 = QA 23 ✅ |
| MESSAGE 제외 | 세션·메시지가 있는 상태에서 벡터 수 비교 | 벡터 수 = QA 수 ✅ |
| 세션 삭제 후 유지 | 기록 저장 → 세션 삭제 | QA `COMPLETED`, 벡터·검색 결과 유지 ✅ |
| `WRONG` 조회·피드백 제공 | `PATCH /api/qa/{qaId}/feedback` `WRONG` | 일반 검색에 포함되고 `latestFeedback: WRONG` 반환, `feedback=WRONG` 필터 동작, 벡터 메타데이터 `WRONG` 반영 ✅ |
| MCP `search_past_qa` | MCP로 저장 후 검색 | `isError: false`, 저장한 QA 1위 ✅ (①) |
| ⑤ RAG 연동 | - | ⑤ 확인 대기 |
| ⑦ REST-005 연동 | - | 웹 로그인 연결 대기 (12-20 기준 웹 로그인·회원가입 미연결) |

## 4. 운영 검증 (Gate C)

| 항목 | 방법 | 결과 |
| --- | --- | --- |
| 사용자별 격리 | 계정 2개가 같은 질문 저장 | 서로의 QA가 검색되지 않음. 남의 qaId 조회·삭제는 `QA_001` ✅ |
| 도메인 필터 | `domain=BILLING`/`TECH` | 해당 도메인 QA만 반환 ✅ |
| 삭제 QA 제외 | 삭제 직후 검색 | 결과에 없음 ✅ |
| 중복 이벤트 | 완료된 QA에 같은 `UPSERT` 3회 | `indexedAt` 그대로, 다시 임베딩하지 않음 ✅ |
| 순서 역전 ① | 평가(v2) 뒤 이전 `UPSERT` | DynamoDB·벡터 모두 v2·최신 피드백 유지 ✅ |
| 순서 역전 ② | 삭제 뒤 이전 `UPSERT` | 벡터가 다시 생기지 않음 ✅ |
| 인덱싱 중 삭제 | 저장 직후 삭제 3회 | QA·벡터 모두 남지 않음 ✅ |
| 임베딩 실패 → 복구 | 인덱싱 Lambda에 잘못된 키를 잠시 넣고 저장 | `FAILED`(`EMBEDDING_REJECTED`) → 키 복구 → `REPUBLISH` `published={FAILED=1}` → `COMPLETED`, 검색됨 ✅ |
| DLQ 이동·알람 | 형식이 잘못된 메시지 1건 발행 | 3회 실패 후 DLQ, `dlq-messages` ALARM, 이메일 수신 ✅ |
| 인덱싱 누락 | 전체 QA·벡터 대조, `VERIFY_VECTORS` | 전부 `COMPLETED`, 버전·모델 일치, 불일치 0 ✅ |
| 경합 보완 | #70: 재처리 횟수 경합, 최신 벡터 다시 쓰기 실패 | 재현 테스트 추가 후 수정, Lambda 재배포 ✅ |

## 5. 검색 품질 평가

평가셋과 스크립트: [`scripts/search-eval`](../scripts/search-eval/README.md). CLF 4개 도메인 × 5개 QA를 저장하고, 원래 질문을 다른 표현으로 바꾼 검색어로 `/api/search`(topK 5)를 호출했다 (2026-12-21).

### 5-1. 순위

| 도메인 | 건수 | Top-1 | Top-3 | MRR |
| --- | --- | --- | --- | --- |
| CONCEPTS | 5 | 100% | 100% | 1.0 |
| SECURITY | 5 | 100% | 100% | 1.0 |
| TECH | 5 | 100% | 100% | 1.0 |
| BILLING | 5 | 100% | 100% | 1.0 |
| 전체 | 20 | 100% | 100% | 1.0 |
| 전체 (도메인 필터) | 20 | 100% | 100% | 1.0 |

헷갈리기 쉬운 짝(보안 그룹과 네트워크 ACL, S3·EBS·EFS, EC2 구매 옵션과 프리 티어 등)도 모두 1위로 구분했다.
평가셋이 20개로 작고 검색어를 담당자가 만들었으므로 실제 사용자 질문보다 쉬울 수 있다. QA가 늘면 다시 잰다.

### 5-2. 유사도

검색어를 서버와 같은 방식(`task: search result | query: ` 접두어, 768차원)으로 임베딩해 테스트 계정 범위에서 S3 Vectors를 조회했다. 유사도 = `1 - distance`.

| 구분 | 최소 | 중앙값 | 최대 |
| --- | --- | --- | --- |
| 정답 QA (20) | 0.638 | 0.724 | 0.825 |
| 저장하지 않은 AWS 주제 (SNS·SQS, Snowball, Route 53, Rekognition) | 0.644 | 0.648 | 0.696 |
| 관계없는 일상 질문 (요리, 토익, 파이썬, 여행) | 0.511 | 0.517 | 0.552 |

정답 중 0.7 미만: s2 0.638, s4 0.679, b2 0.679, c5 0.681, b3 0.690, t5 0.693.

### 5-3. `SEARCH_MIN_SIMILARITY` 제안 ⚠️

같은 AWS 주제는 서로 비슷하게 임베딩되어, "관련 있지만 저장하지 않은 주제"(최고 0.696)와 정답(최소 0.638)은 기준 하나로 나눌 수 없다.

| 값 | 일상 질문 결과 | 저장 안 한 AWS 주제 결과 | 정답 손실 |
| --- | --- | --- | --- |
| 0 (현재) | 가장 가까운 QA가 나옴 | 나옴 | 0/20 |
| **0.6 (제안)** | 나오지 않음 | 나옴 | 0/20 |
| 0.7 | 나오지 않음 | 나오지 않음 | 6/20 |

`0.6`을 제안한다. 정답을 잃지 않으면서 AWS와 관계없는 질문에 엉뚱한 기록을 보여 주지 않는다. `ask_study`(⑤)도 같은 검색을 쓰므로, 관계없는 질문에서 관계없는 기록을 참고 자료로 넣는 일도 줄어든다. 저장하지 않은 AWS 주제에서는 가까운 AWS 기록이 나오는데, 학습 맥락에서는 허용할 만하다고 본다. ECS 환경변수 `SEARCH_MIN_SIMILARITY` 변경과 재배포가 필요하다 (②·① 확인).

## 6. 성능·비용

| 항목 | 값 | 기준 |
| --- | --- | --- |
| 검색 응답시간 (`/api/search`) | 중앙값 548ms, 최대 793ms (10회) / 평가 20회 중앙값 743ms, 최대 1267ms | CloudShell → CloudFront → ALB → ECS 왕복. Gemini 임베딩 + S3 Vectors + DynamoDB 포함 |
| 인덱싱 Lambda 실행시간 | p50 0.81초, p90 3.50초, 평균 1.32초, 최대 4.08초 (59회) | 최근 7일. p90·최대는 콜드 스타트 영향. 제한 30초 |
| 재처리 Lambda 실행시간 | p50 2.17초, p90 2.42초, 최대 3.62초 (75회) | 최근 7일. 제한 5분 |
| 저장 → 검색 가능 | 최소 2초, 중앙값 7초 (QA 9건) | `createdAt` → `indexedAt`. 인덱싱 Lambda 배포 전 저장된 1건(36분)은 백필이라 제외 |
| SQS 처리 메시지 | 67건 / 7일 | |
| AWS 비용 | 12월 누적 사실상 $0 | Lambda·SQS·DynamoDB·S3(Vectors 포함)·Secrets Manager·CloudWatch. 프리 티어 범위 |
| Gemini 호출량·비용 | 확인 필요 | AWS에서 볼 수 없음. Google AI Studio 사용량에서 확인. 호출은 인덱싱 1회/QA + 검색·RAG 1회/요청 |

## 7. 남은 일

- Gemini 호출량·비용 확인 (AI Studio, 키 발급 계정)
- ⑤ `ask_study` RAG 연동 확인, ⑦ 웹 REST-005 연동 확인
- `SEARCH_MIN_SIMILARITY` 값 결정 (5-3절)
- QA가 늘면 평가셋 재측정, 재처리 `Scan`을 sparse GSI로 교체 검토 ([indexing-lambda.md](indexing-lambda.md) 5-3)
