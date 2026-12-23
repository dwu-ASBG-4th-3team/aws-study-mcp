# 인덱싱·재처리 Lambda 구현·배포

> 담당: ④ 의미 검색 · 처리 규칙은 [indexing.md](indexing.md)와 [erd-spec.md](erd-spec.md) 4.3(PR #22 기준)을 따릅니다.

## 1. 구현 위치

서버와 같은 레포·같은 Java 코드입니다. Gemini 임베딩(`GeminiEmbeddingProvider`)과 이벤트 형식(`IndexingEvent`)을 서버와 같이 씁니다. Spring은 띄우지 않습니다.

| 클래스 | 역할 |
| --- | --- |
| `indexing/IndexingHandler` | Lambda 진입점. SQS 배치를 받아 실패한 메시지만 `batchItemFailures`로 돌려줌 |
| `indexing/IndexingProcessor` | 메시지 1건 처리 (UPSERT·UPDATE_META·DELETE, version 충돌 재처리, FAILED 기록) |
| `indexing/QaIndexStore` | DynamoDB. 임베딩 속성만 `UpdateItem`, 모든 쓰기에 `version` 조건 |
| `indexing/S3VectorStore` | S3 Vectors 저장·조회·삭제. 메타데이터는 [search-api.md 9절](search-api.md#9-벡터-메타데이터-인덱스-qa-index-gemini-v1) 키 전체 |

**처리 요약**

1. QA를 강한 일관성으로 읽음. 없으면 벡터 삭제 후 끝
2. 같은 버전·같은 모델로 이미 끝났으면(`COMPLETED`, `indexedVersion = version`, `embeddingModel = 현재 모델`) 아무것도 안 함
3. `PROCESSING` 기록 (같은 버전·모델로 끝난 항목은 바꾸지 않는 조건)
4. 임베딩. `UPDATE_META`이고 현재 모델 벡터가 있으면 기존 값 재사용
5. `PutVectors` (메타데이터 전체, `qaVersion` 포함)
6. QA 다시 읽음. 삭제됐으면 벡터 삭제. `version`이 바뀌었으면 같은 실행에서 1부터 다시(최대 3회, 같은 질문이면 임베딩 재사용)
   - 이때는 다른 작업이 최신 버전을 이미 `COMPLETED`로 끝냈어도 건너뛰지 않고 최신 내용으로 벡터를 다시 씁니다. 이 실행이 방금 이전 버전 벡터로 최신 벡터를 덮어썼을 수 있기 때문입니다(상태는 `PROCESSING`으로 되돌리지 않음). 다시 쓰기(임베딩 포함)가 실패하면 `PENDING`으로 바꾼 뒤 실패로 반환해 재전달에서 다시 씁니다.
7. `COMPLETED`, `embeddingModel`, `indexedAt`, `indexedVersion` 기록, `embeddingError` 삭제

**오류**

| 오류 | 처리 | `embeddingError` |
| --- | --- | --- |
| Gemini 400·401·403, 차원 불일치 | `FAILED` 기록, 메시지 성공 처리 | `EMBEDDING_REJECTED` |
| Gemini 429 | 메시지 실패 → SQS 재전달. 3번째 수신이면 `FAILED`도 기록 → DLQ | `EMBEDDING_RATE_LIMITED` |
| Gemini 5xx·시간 초과·네트워크 | 위와 같음 | `EMBEDDING_UNAVAILABLE` |
| DynamoDB·S3 Vectors 오류(권한 포함) | 위와 같음. 원인을 고친 뒤 DLQ 재드라이브 | `AWS_ERROR` |
| version 충돌 3회 연속 | 메시지 실패 → SQS 재전달. 3번째 수신이면 `FAILED`도 기록 → DLQ | `VERSION_CONFLICT` |
| 모르는 `schemaVersion`·`op`, 잘못된 JSON | 메시지 실패 → 3회 뒤 DLQ | - |

`FAILED`를 기록하지 못하면(DynamoDB 오류, 그 사이 다시 바뀜) 메시지를 성공 처리하지 않고 실패로 돌려 다시 전달받습니다. 그래서 QA가 `PROCESSING`에 남은 채 메시지만 사라지는 일이 없습니다.

`embeddingAttempts`는 인덱싱 Lambda가 올리지 않습니다. 재처리 Lambda가 다시 발행할 때 올리고(5절), 인덱싱이 `COMPLETED`로 끝나면 `embeddingError`와 함께 지웁니다.

## 2. 빌드

```bash
./gradlew indexingLambdaZip
```

`build/distributions/indexing-lambda.zip`(약 37MB)이 만들어집니다. 인덱싱·재처리 Lambda가 같은 zip을 쓰고 핸들러만 다릅니다. 서버 전용 의존성(Spring 웹·MCP·Swagger, Netty 등)은 뺐고, 로그 설정은 `src/lambda/resources/logback.xml`(INFO)을 씁니다. 50MB 미만이라 콘솔에서 바로 업로드할 수 있습니다.

## 3. Lambda 설정

| 항목 | 값 |
| --- | --- |
| 이름 | `clfqa-dev-indexing` |
| 런타임 | Java 21 (dev는 x86_64) |
| 핸들러 | `com.asbg.awsstudymcp.indexing.IndexingHandler::handleRequest` |
| 메모리 | 512MB |
| 제한시간 | 30초 (큐 가시성 제한시간 180초의 1/6) |
| 실행 역할 | `clfqa-dev-indexing-lambda-role` (아래 권한) |
| VPC | 연결 안 함 (Gemini 호출에 NAT 불필요, ⑦ 확인 중) |

**환경변수**

| 이름 | 값 | 필수 |
| --- | --- | --- |
| `DYNAMODB_TABLE_NAME` | `clfqa-dev-qa` | O |
| `GEMINI_SECRET_ID` | `clfqa/dev/gemini-api-key` (일반 문자열 시크릿) | O |
| `S3_VECTORS_BUCKET` | 기본 `clf-qa-vectors-dev` | |
| `S3_VECTORS_INDEX` | 기본 `qa-index-gemini-v1` | |
| `GEMINI_EMBEDDING_MODEL` | 기본 `gemini-embedding-2` | |
| `GEMINI_EMBEDDING_DIM` | 기본 `768` | |
| `GEMINI_EMBEDDING_TIMEOUT_SECONDS` | 기본 `10` | |

`AWS_REGION`은 Lambda가 넣어 줍니다. API Key는 환경변수에 넣지 않고 시크릿 ID만 넣습니다.

**SQS 트리거 (이벤트 소스 매핑)**

| 항목 | 값 |
| --- | --- |
| 큐 | `clfqa-dev-indexing` |
| 배치 크기 | 10 |
| 배치 항목 실패 보고 | 켬 (`ReportBatchItemFailures`) |
| 최대 동시성 | 2 (Gemini 호출 한도 보호) |

메시지 10개를 한 실행에서 차례로 처리하므로, Gemini 응답이 느리면 30초 안에 못 끝날 수 있습니다. 시간 초과가 보이면 배치 크기를 줄입니다(시간 초과된 배치는 통째로 다시 전달되고, 처리가 멱등이라 결과는 같습니다).

## 4. 실행 역할 권한

| 서비스 | 액션 | 리소스 |
| --- | --- | --- |
| SQS | `ReceiveMessage`, `DeleteMessage`, `GetQueueAttributes`, `ChangeMessageVisibility` | `clfqa-dev-indexing` |
| DynamoDB | `GetItem`, `UpdateItem` | `clfqa-dev-qa` |
| S3 Vectors | `PutVectors`, `GetVectors`, `DeleteVectors` | `clf-qa-vectors-dev/index/qa-index-gemini-v1` |
| Secrets Manager | `GetSecretValue` | `clfqa/dev/gemini-api-key` |
| CloudWatch Logs | `CreateLogGroup`, `CreateLogStream`, `PutLogEvents` | `/aws/lambda/clfqa-dev-indexing` |

DLQ로 옮기는 것은 SQS 재드라이브 정책이 하므로 Lambda에 DLQ 권한은 필요 없습니다. 재처리 Lambda(`ListVectors`, `Scan`, `SendMessage`)는 따로 만듭니다.

## 5. 재처리 Lambda

인덱싱이 끝나지 않았거나 벡터와 맞지 않는 QA를 찾아 인덱싱 큐에 다시 발행합니다(`indexing/Reprocessor`). 실제 처리는 인덱싱 Lambda가 합니다.

### 5-1. 다시 발행 (`REPUBLISH`, 30분마다)

`Scan`(`SK begins_with "QA#"`)으로 QA를 모두 읽고 아래에 해당하면 발행합니다.

| 대상 | 조건 | 이벤트 |
| --- | --- | --- |
| 발행 누락 | `PENDING`·`PROCESSING`이고 `updatedAt`이 10분 이상 지남 | `UPSERT` |
| 실패 | `FAILED` | `UPSERT` |
| 모델 불일치 | `COMPLETED`지만 `embeddingModel != 현재 모델` (`updatedAt` 조건 없음) | `UPSERT` |
| 메타데이터 반영 누락 | `COMPLETED`지만 `indexedVersion != version`이고 `updatedAt`이 10분 이상 지남 | `UPDATE_META` |

- 발행 전에 `embeddingAttempts`를 조건부로 1 올립니다(`< 5`일 때만, `version` 그대로이고 그 사이 같은 버전·현재 모델로 완료되지 않았을 때만). 5가 되면 자동 재처리를 멈추고 `자동 재처리 중단` 경고 로그를 남깁니다(CloudWatch 지표 필터로 알람). 발행이 실패해도 올린 횟수는 그대로 둡니다.
- 한 번에 최대 500개까지 발행하고, 남은 것은 다음 실행이 이어서 합니다.
- **G0 백필**: 인덱싱 없이 저장된 G0 QA는 `PENDING`이라 첫 실행이 자동으로 발행합니다. 별도 스크립트가 필요 없습니다.

### 5-2. 벡터 정합성 점검 (`VERIFY_VECTORS`, 하루 1회)

`ListVectors`(메타데이터 포함)로 벡터를 모두 읽고, 메타데이터의 `userId`로 DynamoDB를 `BatchGetItem`(강한 일관성)합니다.

| 상황 | 처리 |
| --- | --- |
| QA가 없음 (삭제 이벤트 발행 실패 등) | 벡터 삭제 |
| QA는 같은 버전·모델로 완료인데 벡터 `qaVersion ≠ indexedVersion` (벡터 저장 뒤 Lambda 중단) | QA를 `PENDING`으로 돌리고 `UPSERT` 발행. `COMPLETED` 그대로면 인덱싱 Lambda가 건너뛰기 때문 |
| 메타데이터에 `userId`가 없음 | 건드리지 않고 경고 로그 |

### 5-3. 설정

| 항목 | 값 |
| --- | --- |
| 이름 | `clfqa-dev-indexing-reprocess` |
| 런타임·zip | 인덱싱 Lambda와 같음 |
| 핸들러 | `com.asbg.awsstudymcp.indexing.ReprocessHandler::handleRequest` |
| 메모리 | 512MB |
| 제한시간 | 5분 |
| 실행 역할 | `clfqa-dev-indexing-reprocess-lambda-role` |
| 트리거 | EventBridge Scheduler 2개: `rate(30 minutes)` 입력 `{"mode":"REPUBLISH"}`, `cron(0 4 * * ? *)`(KST 13시) 입력 `{"mode":"VERIFY_VECTORS"}` |

**환경변수**

| 이름 | 값 | 필수 |
| --- | --- | --- |
| `DYNAMODB_TABLE_NAME` | `clfqa-dev-qa` | O |
| `INDEXING_QUEUE_URL` | `https://sqs.ap-northeast-2.amazonaws.com/202111353453/clfqa-dev-indexing` | O |
| `S3_VECTORS_BUCKET`, `S3_VECTORS_INDEX` | 인덱싱 Lambda와 같음 | |
| `GEMINI_EMBEDDING_MODEL` | 기본 `gemini-embedding-2`. 인덱싱 Lambda와 같은 값 | |

Gemini는 호출하지 않으므로 API Key가 필요 없습니다.

**실행 역할 권한**

| 서비스 | 액션 | 리소스 |
| --- | --- | --- |
| DynamoDB | `Scan`, `BatchGetItem`, `UpdateItem` | `clfqa-dev-qa` |
| S3 Vectors | `ListVectors`, `GetVectors`, `DeleteVectors` (메타데이터를 같이 읽으려면 `GetVectors`도 필요) | `clf-qa-vectors-dev/index/qa-index-gemini-v1` |
| SQS | `SendMessage` | `clfqa-dev-indexing` |
| CloudWatch Logs | `CreateLogGroup`, `CreateLogStream`, `PutLogEvents` | `/aws/lambda/clfqa-dev-indexing-reprocess` |

Scheduler가 이 Lambda를 호출하려면 Scheduler 실행 역할(`clfqa-dev-indexing-scheduler-role`)에 `lambda:InvokeFunction`이 필요합니다. 실제 환경 검증 결과와 알람은 [search-verification.md](search-verification.md)에 정리했습니다.

⚠️ `Scan`은 데이터가 커지면 비용이 늘어납니다. 그때는 미완료 QA에만 값을 넣는 sparse GSI로 바꿉니다.
