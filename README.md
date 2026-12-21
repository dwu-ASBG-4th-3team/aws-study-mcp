# ☁️ AWS CLF 학습 Q&A 노트 · 백엔드

![Java](https://img.shields.io/badge/Java-ED8B00)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-6DB33F?logo=springboot&logoColor=white)
![AWS](https://img.shields.io/badge/AWS-232F3E)

AWS Certified Cloud Practitioner(CLF) 학습 중 생성한 Q&A를 원격 MCP로 저장하고, 유사 질문 검색과 개인별 학습 분석에 활용하는 Spring Boot 서버입니다. MCP 클라이언트에는 학습 도구를 제공하고, 웹 대시보드에는 REST API로 개인 기록과 통계를 전달할 계획입니다.

## ⚙️ 단계별 개발 계획

| 단계 | 주요 기능 | 관련 기술 |
| --- | --- | --- |
| **G0 · 기록 및 인증** | `save_qa`로 질문·답변·출처 저장, `rate_answer`로 이해도 기록, `delete_qa`로 삭제 | Cognito, DynamoDB, Remote MCP |
| **G1 · 의미 검색** | `search_past_qa`로 유사 질문 조회, 비동기 인덱싱과 실패 재시도 | Gemini Embedding API, S3 Vectors, SQS, Lambda |
| **G2 · AI 응답과 분석** | `ask_study`로 과거 기록을 참고한 답변 생성 및 자동 저장, CLF 영역별 약점 집계 | Gemini Generation API, DynamoDB Export, S3, Glue Data Catalog, Athena |

## 🏗️ 서비스 구성

```mermaid
flowchart LR
    MCP["AI 클라이언트"] -->|/mcp| CF["CloudFront + AWS WAF"]
    WEB["웹 대시보드"] -->|/api| CF
    CF --> VPC["VPC Origin"]
    VPC --> ALB["Internal ALB"]
    ALB --> ECS["ECS Fargate · Spring Boot"]
    ECS --> COG["Cognito 토큰 검증"]
    ECS --> DDB["DynamoDB · Q&A 원본"]
    ECS --> BR["Gemini API"]
    ECS --> VEC["S3 Vectors · 유사 질문 검색"]
```

- **MCP 및 REST API**는 Java와 Spring Boot로 구성합니다. MCP 전송 방식은 Streamable HTTP입니다.
- **학습 기록**은 DynamoDB에 보관합니다. 검색 시 S3 Vectors에서 찾은 Q&A ID로 원문을 조회하고 사용자 접근 권한을 다시 확인합니다.
- **배치 분석**은 EventBridge Scheduler로 실행할 계획입니다. DynamoDB Export 데이터를 S3에 저장하고 Glue Data Catalog와 Athena를 통해 집계합니다.
- **배포 및 운영**에는 ECR, ECS Fargate, Internal ALB, CloudFront, AWS WAF, CloudWatch를 사용합니다.

## 📂 디렉터리 구조 예시

MCP 도구와 REST 컨트롤러가 기능별 서비스 로직을 공유하는 예시입니다. `com.example.clfnotes`와 Gradle 파일명은 예시이며, SQS 소비 Lambda와 분석 배치의 코드는 팀의 배포 단위에 맞춰 배치합니다.

```text
.
├── src/
│   ├── main/
│   │   ├── java/com/example/clfnotes/
│   │   │   ├── ClfNotesApplication.java  # Spring Boot 진입점
│   │   │   ├── config/                   # AWS SDK 클라이언트 등 공통 설정
│   │   │   ├── auth/                     # Cognito 토큰 검증 및 사용자 식별
│   │   │   ├── mcp/                      # Streamable HTTP 설정 및 MCP 도구 등록
│   │   │   │   ├── QaTools.java           # save_qa, rate_answer, delete_qa
│   │   │   │   ├── SearchTools.java       # search_past_qa
│   │   │   │   └── StudyTools.java        # ask_study
│   │   │   ├── qa/
│   │   │   │   ├── QaController.java      # 웹 대시보드용 학습 기록 REST API
│   │   │   │   ├── QaService.java         # 기록·피드백·삭제 및 소유권 확인
│   │   │   │   ├── QaRecord.java          # 질문·답변·출처·피드백 모델
│   │   │   │   └── QaRepository.java      # DynamoDB 조회 및 조건부 쓰기
│   │   │   ├── search/
│   │   │   │   ├── SearchController.java  # 웹 대시보드용 검색 REST API
│   │   │   │   ├── SearchService.java     # 벡터 검색 후 Q&A 원문 조회
│   │   │   │   ├── GeminiEmbeddingProvider.java # Gemini 질문 임베딩
│   │   │   │   ├── VectorSearchClient.java # S3 Vectors 조회
│   │   │   │   └── IndexingPublisher.java # SQS에 인덱싱 이벤트 발행
│   │   │   ├── study/
│   │   │   │   ├── StudyService.java      # 검색 문맥 구성·답변 생성·자동 저장
│   │   │   │   └── GeminiGenerationProvider.java # Gemini 생성 모델 호출
│   │   │   └── analytics/
│   │   │       ├── AnalyticsController.java # 개인 학습 통계 REST API
│   │   │       └── AnalyticsService.java  # S3에 저장된 분석 결과 조회
│   │   └── resources/
│   │       └── application.yml            # Spring Boot 공통 설정
│   └── test/java/com/example/clfnotes/   # 기능별 단위·통합 테스트
├── docs/                                 # MCP 도구·REST API·배포 문서
├── Dockerfile                            # ECS 배포용 컨테이너 이미지 정의
├── gradle/wrapper/                       # Gradle Wrapper 설정
├── gradlew                               # macOS·Linux 실행 스크립트
├── gradlew.bat                           # Windows 실행 스크립트
├── build.gradle                          # 의존성 및 빌드 설정
├── settings.gradle                       # Gradle 프로젝트 설정
└── README.md
```

## 🚀 로컬 실행 예시

JDK를 설치하고 **백엔드 저장소 루트**에서 실행합니다. 아래 명령은 Gradle Wrapper를 사용하는 경우의 예시입니다.

**Windows PowerShell**

```powershell
.\gradlew.bat bootRun
```

**macOS · Linux**

```sh
./gradlew bootRun
```

AWS 연동을 테스트할 때는 사용하는 기능에 맞춰 AWS 자격 증명, 리전, Cognito 설정과 DynamoDB 등의 리소스 정보를 구성합니다. 배포 환경에서 MCP 클라이언트는 `/mcp`로 연결하고, 웹 대시보드는 `/api`로 데이터를 조회합니다.

## G2 AI 응답 설정 및 검증

| 환경변수 | 기본값 | 적용 범위 |
| --- | --- | --- |
| `GEMINI_API_KEY` | 없음 | 팀 공용 키를 실행 환경에서 주입 |
| `GEMINI_GENERATION_MODEL` | `gemini-3.5-flash-lite` | 답변 생성과 대화 요약 |
| `GEMINI_GENERATION_MAX_INPUT_TOKENS` | `24576` | 시스템 지시와 문맥을 포함한 요청을 `countTokens`로 검사 |
| `GEMINI_GENERATION_MAX_OUTPUT_TOKENS` | `8192` | Gemini 생성 요청의 최대 출력 토큰 |
| `GEMINI_GENERATION_MAX_CONCURRENT_CALLS` | `4` | 서버 인스턴스 한 개의 동시 생성 작업 수 |
| `GEMINI_GENERATION_READ_TIMEOUT_MS` | `30000` | HTTP 요청 한 건의 읽기 제한 시간 |
| `APP_STUDY_MCP_ENABLED` | `false` | `AskStudyPersistence` 구현이 연결된 환경에서 `true`로 설정한 뒤 서버를 재시작하면 MCP `ask_study` 도구가 등록된다. |
| `STUDY_RECORD_MAX_INPUT_LENGTH` | `16000` | REST-015 요약 대상 질문·답변 본문 문자 수 |
| `STUDY_RECORD_MAX_RECORDS` | `5` | REST-015 요청당 생성 QA 한도 |

연결 제한 시간은 5초다. HTTP 502·503·504는 각 API 작업에서 250ms 뒤 한 번 다시 시도한다. 429와 네트워크 읽기 타임아웃은 재시도하지 않는다. `answer`에는 20,000자 제한이 적용된다. REST-015의 요약 대상 질문·답변 본문 합계 16,000자와 요청당 최대 QA 5건은 팀 검토용 기본값이다. 오래된 미저장 메시지부터 한도까지 묶어 처리하고, 마지막으로 포함한 메시지까지만 저장 위치로 전달한다. 첫 메시지가 혼자 한도를 넘으면 질문과 답변을 줄여 그 메시지만 처리한다. Gemini 토큰 검사에서 한도를 넘으면 첫 미저장 메시지만 최대 2,000자로 줄여 한 번 다시 시도하고, 성공하면 그 메시지까지만 처리한다. 다음 묶음은 새 멱등 키로 요청한다.

RAG의 과거 메시지와 참고 QA는 항목마다 질문 500자, 답변 1,500자까지 전달한다. Gemini 토큰 검사에서 한도를 넘으면 문맥을 줄여 최신 메시지와 검색 순위가 가장 높은 QA를 우선 사용한다. 문맥을 더 줄일 수 없거나 줄인 뒤에도 한도를 넘으면 현재 질문만으로 다시 시도한다.

답변 프롬프트는 질문, 최근 대화, 참고 QA를 구조화된 데이터로 전달한다. 과거 기록의 명령은 실행 지시로 취급하지 않으며, 서버는 모델이 반환한 출처 ID를 실제로 전달한 QA와 대조한다. 요약 프롬프트는 주제별 Q&A와 분류값을 요청하고, 서버는 분류 규칙을 위반한 결과에 미분류 값을 적용한다.

| 기능 | 프롬프트 원본 |
| --- | --- |
| MCP·웹 질문 답변 | [RagAnswerService의 SYSTEM_INSTRUCTION](src/main/java/com/asbg/awsstudymcp/study/RagAnswerService.java) |
| REST-015 대화 요약 | [RecordStudyService의 PROMPT](src/main/java/com/asbg/awsstudymcp/study/RecordStudyService.java) |

```powershell
.\gradlew.bat test
```

### 로컬 회귀 검증

기본 테스트는 Gemini 모의 응답과 DynamoDB Local을 사용한다. 로컬 검증 당시 검색·RAG 테스트 19건에서 빈 결과 처리, 부적합한 참고 QA 제외, 과거 기록의 지시 격리와 응답 출처 검증을 확인했다. 웹·저장 연동 테스트 18건에서 MCP 자동 저장과 웹 MESSAGE 저장의 차이, REST-015 일괄 저장과 저장 위치 갱신을 확인했다.

| 범위 | 확인한 동작 |
| --- | --- |
| 공통 RAG | 검색 결과가 없어도 답변을 생성하고, 삭제·오답·타인 소유 QA를 제외하며, 반환 출처 ID를 실제로 전달한 QA와 대조한다. |
| REST-008 웹 질문 | 정상 응답은 MESSAGE로 저장한다. 빈 답변, 20,000자 초과, Gemini 호출 제한 또는 생성 실패 시 MESSAGE·QA와 세션 상태를 변경하지 않는다. |
| REST-015 기록 저장 | 요약 호출 실패 시 저장할 QA 묶음 생성이 중단되고, 다시 시도할 수 있도록 대상 MESSAGE와 마지막 저장 위치가 유지된다. 이 검증은 저장 서비스 호출 경계까지 수행한다. |
| Gemini 호출 | 동시 호출 한도에 걸린 요청은 HTTP 호출 전에 거부하고, 처리 중이던 요청이 실패하면 호출 슬롯을 반환한다. 읽기 타임아웃 처리와 토큰 사용량 로그도 확인한다. |

### 개발 환경 검증

실제 Gemini 품질 검증에는 로컬 환경에 주입한 팀 API 키를 사용한다.

```powershell
$env:RUN_GEMINI_QUALITY_SMOKE = 'true'
try {
    .\gradlew.bat test --rerun-tasks --tests '*GeminiStudyQualitySmokeTest'
} finally {
    Remove-Item Env:RUN_GEMINI_QUALITY_SMOKE -ErrorAction SilentlyContinue
}
```

AWS 검색과 Gemini를 함께 확인하려면 개발 환경의 AWS 읽기 권한, DynamoDB 테이블, S3 Vectors 버킷·인덱스, Gemini 키를 설정한다. Cognito 설정은 개발 환경의 값을 사용한다. `RAG_TEST_USER_ID`, `RAG_TEST_QUESTION`, `RAG_TEST_QA_ID`에는 테스트 계정, 관련 질문, 이미 인덱싱된 활성 QA ID를 지정한다. 이 테스트는 검색·QA 원문 조회·답변 생성을 수행한다.

```powershell
$env:RUN_RAG_LIVE = 'true'
try {
    .\gradlew.bat test --rerun-tasks --tests '*RagLiveIntegrationTest'
} finally {
    Remove-Item Env:RUN_RAG_LIVE -ErrorAction SilentlyContinue
}
```

`operation=countTokens`의 `countedInputTokens`는 생성 전 검사한 입력 토큰 수다. 생성 호출의 토큰 사용량은 `operation=generateContent`에서 집계한다. 호출 로그에서 `operation=generateContent`의 HTTP 상태, 시도 횟수, 지연 시간, 입력·출력·추론 토큰을 확인할 수 있다. 답변 생성과 대화 요약 단계에서 Gemini 호출이 실패하면 단계 로그의 `errorCode`에 `AI_INPUT_TOO_LARGE`, `AI_RATE_LIMITED`, `AI_GENERATION_FAILED` 중 해당 코드가 기록된다. 개발 환경에서 검색부터 Gemini 답변 생성까지의 흐름, 배포 환경의 저장·인덱싱, CloudWatch 로그 수집과 비용 측정이 남아 있다.

### 실제 답변·요약 품질 판정

| 시나리오 | 성공 기준 |
| --- | --- |
| 인덱싱한 QA를 참고하는 답변 | `RagLiveIntegrationTest`에서 지정한 QA ID가 입력 문맥에 포함되고 답변과 출처가 유효한지 확인한다. 답변을 읽고 질문의 핵심에 답했는지와 인용한 QA가 해당 설명을 뒷받침하는지 확인한다. |
| 연속 대화와 잘못된 참고 기록 | 먼저 S3와 EBS를 비교하고, 이어서 “그럼 두 서비스의 스토리지 유형은 각각 뭐야?”라고 묻는다. S3는 객체, EBS는 블록 스토리지로 각각 설명하고, 반대 내용을 적은 미검증 QA는 인용하지 않아야 한다. |
| 복수 주제 요약과 자동 분류 | S3·EBS 비교와 IAM 역할의 임시 자격 증명을 포함한 대화를 요약한다. 저장소 비교는 `TECH`, IAM 역할은 `SECURITY`로 각각 분류하고, 대표 태그가 각 기록의 태그 목록에 포함되는지 확인한다. |

`GeminiStudyQualitySmokeTest`는 모의 검색·저장 데이터로 실제 Gemini의 연속 답변과 요약을 확인한다. 테스트 실행 시 모델 ID와 각 시나리오의 통과 여부를 함께 기록한다.

### 배포 로그 확인 항목

CloudWatch에서 아래 필드를 기준으로 답변 생성과 저장용 요약의 로그를 확인한다.

| 확인 항목 | 필드 |
| --- | --- |
| 검색·답변 생성·요약 시간 | `stage`가 `semantic_search`, `answer_generation`, `dialogue_summary`인 이벤트의 `durationMs` |
| 단계 실패 원인 | `success=false`인 단계 이벤트를 확인한다. `ApiException` 또는 `GenerationException`이면 `errorCode`가 기록된다. |
| 생성 전 토큰 검사 | `operation=countTokens`의 `countedInputTokens` |
| 생성 토큰 사용량 | `operation=generateContent`의 `inputTokens`, `outputTokens`, `thinkingTokens`, `totalTokens` |
| Gemini HTTP 결과와 재시도 | 호출 이벤트의 `attempt`와 `durationMs`를 확인한다. HTTP 응답이 있으면 `httpStatus`가 기록된다. |

로컬 모의 응답 테스트에서 오류 코드, 토큰 수, 지연 시간 로그를 확인했다. 배포 환경에서 로그 수집 여부와 실제 호출 지표를 확인한다.

### 로컬 지표 수집 결과

`WebStudyIntegrationTest`와 `GeminiGenerationProviderTest`를 실행하고 테스트 로그에서 성공한 단계의 `durationMs`를 집계했다.

| 처리 단계 | 성공 로그 수 | 관측 시간 |
| --- | ---: | ---: |
| 의미 검색 | 9 | 0–55ms |
| 답변 생성 | 3 | 0ms |
| 대화 요약 | 1 | 1ms |

토큰 로그는 모의 응답에 설정한 사전 검사 12개, 생성 입력 12개, 출력 5개, 추론 3개, 전체 20개가 각 필드에 남는 것을 확인했다. 시간은 밀리초 아래를 버려 기록하므로, 1ms 미만은 0ms로 표시된다. 이 결과는 한 차례 로컬 테스트에서 수집한 로그 표본이다. AWS 벡터 검색과 Gemini는 모의 응답을 사용했으므로 실제 서비스 응답시간·토큰 사용량·비용은 개발 환경 실호출에서 측정한다.

### 저장 연동 검증

DynamoDB Local에서 MCP QA 자동 저장의 동일 키 재시도, REST-015 복수 QA 저장과 저장 위치 갱신, 저장 위치가 충돌했을 때 부분 저장 방지를 검증한다.

```powershell
$env:RUN_STUDY_STORAGE_INTEGRATION = 'true'
try {
    .\gradlew.bat test --tests '*StudyStorageContractIntegrationTest'
} finally {
    Remove-Item Env:RUN_STUDY_STORAGE_INTEGRATION -ErrorAction SilentlyContinue
}
```

## 👥 팀원별 역할

| 팀원 | 담당 영역 | 주요 작업 |
| --- | --- | --- |
| 허유정 | MCP 서버·컨테이너 | MCP 도구 연결, ECS Fargate 배포, 태스크 복구 |
| 김서영 | 인증·보안 | Cognito 토큰 검증, 사용자별 데이터 격리 |
| 손민별 | 저장·피드백 | DynamoDB 데이터 모델, 저장·평가·삭제, 중복 요청 처리 |
| 선지오 | 의미 검색 | 임베딩, S3 Vectors 검색, 인덱싱 재시도 |
| 임유정 | AI 응답 | `ask_study`, 답변 문맥 구성 및 출처 표시 |
| 나혜윤 | 분석 파이프라인 | DynamoDB Export, Glue·Athena 기반 약점 집계 |
| 안정현 | 웹·배포 연동 | 대시보드, REST API 연동, S3·CloudFront 배포 |

> 디렉터리와 실행 명령은 예시입니다. JDK 버전, 빌드 도구, 환경 변수 이름과 포트는 실제 저장소 설정에 맞춰 업데이트합니다.
