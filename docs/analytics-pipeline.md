# Gate A3 정기 학습 분석

2026-12-22 KST 기준 정기 게시 3회와 마지막 QA 삭제 후 정상 0건 갱신·조회까지 확인했다. 웹 답변 처리 마커를 지원하는 Result를 배포했다. 실제 마커 포함 배치 검증과 공용 Scheduler 경보 원인 확인은 남아 있다.
[Gate A1 분석 근거](../analytics/README.md) · [INT-006과 REST 계약](analytics-api.md) · [삭제 정책](erd-spec.md)

## AWS 구축 현황

서울 리전(ap-northeast-2)의 콘솔 구축 기록과 배포 후 읽기 전용 조회 결과를 정리했다. 검증 시각은 별도 표기가 없으면 KST다.

|서비스|확인된 구성|
|---|---|
|DynamoDB|clfqa-dev-qa, PITR 활성, 복구 기간 35일|
|S3|clfqa-dev-analytics-asbg4, SSE-S3, 버전 관리 비활성, 퍼블릭 액세스 차단 활성, 버킷 정책 없음, Bucket owner enforced, 객체 잠금 비활성|
|Lifecycle|raw/snapshots/ 및 athena-output/ 7일, results/users/ 및 batch-state/ 자동 만료 규칙 없음|
|Glue|clfqa_dev_analytics.qa_export, JSON, 파티션 없음, org.apache.hadoop.mapred.TextInputFormat, org.apache.hadoop.hive.ql.io.HiveIgnoreKeyTextOutputFormat, org.openx.data.jsonserde.JsonSerDe, case.insensitive=true|
|Athena|clfqa-dev-analytics 활성, 엔진 3, 클라이언트 설정 재정의 활성, s3://clfqa-dev-analytics-asbg4/athena-output/ 강제, 쿼리당 100MB 스캔 제한, CloudWatch 지표 게시 활성|
|CloudWatch|분석 필터 7개, 경보 8개, Lambda 로그 그룹 3개 각각 7일 보존|

7일 이후 원본이나 CSV가 만료되면 상태만으로 해당 실행을 재현할 수 없다. 파일 부재를 정상 빈 입력으로 해석하지 않는다. 기존 결과를 유지하고 다음 정상 스냅샷으로 복구한다. PITR 35일은 중간 파일의 보존을 연장하지 않는다. 버전 관리가 꺼져 있어 이전 객체 버전으로 복구할 수 없다. Glue는 기존 스키마와 SerDe를 유지하고 Location만 갱신한다. Athena 스캔량 100MB와 Result CSV 32MiB 제한은 별개다.

## 함수와 배포물

Python 3.13 x86_64를 사용한다. A1 표준 라이브러리와 zoneinfo, datetime.UTC를 지원하며 로컬 3.13에서 세 핸들러를 함께 검증한다.
런타임 내장 SDK 차이를 피하도록 boto3와 botocore 1.45.3, tzdata 등 전체 의존성을 requirements.txt로 고정한다.
[Python Lambda 패키징](https://docs.aws.amazon.com/lambda/latest/dg/python-package.html)

|함수|핸들러|Timeout / Memory|책임|
|---|---|---|---|
|clfqa-dev-analytics-start|pipeline.handlers.start|60초 / 256 MB|INT-004 이벤트, PITR, Export, 최초 예약|
|clfqa-dev-analytics-check|pipeline.handlers.check|60초 / 256 MB|INT-005 Export 확인, 공유 Glue 변경, Athena 제출과 확인, Result 예약|
|clfqa-dev-analytics-result|pipeline.handlers.result|300초 / 512 MB|INT-005 CSV 처리, 지표 계산, 검증, 사용자별 체크포인트와 조건부 게시|

세 함수의 임시 저장 공간은 각각 512MB이며 VPC 연결과 Function URL은 없다. 12월 19일 공통 ZIP을 배포했고 12월 21일 13:31:37 KST에 Check만 교체했다. 실행 역할, Handler, 메모리, 제한 시간, 환경변수는 유지했다. 각 AWS CodeSha256과 로컬 파일의 해시가 일치했다.

|함수|배포물|CodeSha256|
|---|---|---|
|Start 운영본 및 Result 구버전(마커 미지원)|`build/analytics/analytics-lambda.zip`|`/PKOQPb10lmIg/eOIloKvo15FPdEwYYqKaFVDaX7450=`|
|Result (12월 22일 교체)|`build/analytics/web-answer-compatibility-20261222/analytics-lambda.zip`|`qIGOzK+vV2XXn1rs5H8jOkpQzOyhGDP8um7E5ESexVY=`|
|Check 최초 감시 버전(롤백용)|`build/analytics/monitoring-20261221/analytics-lambda.zip`|`2msPDZzeDPWtRBPOMx3SBk2GXimCgIR+mjmYgEfTlnU=`|
|Check 최종|`build/analytics/monitoring-final-20261221/analytics-lambda.zip`|`OVjMzD0U8ihQCdykmQI22IbC7DXeOWpkRsCBxZbddro=`|

2026-12-21 14:57:45 KST에 `clfqa-dev-analytics-check`만 다시 배포했다. 세 함수 모두 Active / Successful이며 설정과 IAM 역할을 유지했다. 최종 ZIP의 실행 소스 13개가 작업본과 일치했고 최초 감시 버전과 비교해 `pipeline/recovery.py`와 `pipeline/monitor.py`만 달라졌다. 기존 ZIP과 롤백용 ZIP은 보존했다. 추가 AWS 리소스 없이 기존 2분 복구 예약을 재사용했다.
루트는 pipeline/, extract.sql, build_results.py 및 SDK 의존성이다. 테스트와 사용자 fixture는 제외한다.
저장소 루트 PowerShell에서 다음과 같이 재현한다. build/a3-deps는 비어 있는 디렉터리에서 준비한다.

```powershell
python -m pip install --no-compile --only-binary=:all: --platform manylinux2014_x86_64 --python-version 3.13 --target build/a3-deps -r analytics/requirements.txt
$env:PYTHONPATH='build/a3-deps'
python -B -m unittest discover -s analytics
python -B -c "import sys; from pathlib import Path; sys.path.insert(0,'analytics'); import package_lambda as p; p.BUILD=p.BUILD/'rebuild'; p.package(Path('build/a3-deps').resolve())"
$env:GEMINI_API_KEY=''
$env:RUN_GEMINI_SMOKE='false'
$env:RUN_GEMINI_QUALITY_SMOKE='false'
$env:RUN_RAG_LIVE='false'
$env:RUN_STUDY_STORAGE_INTEGRATION='false'
.\gradlew.bat test --rerun-tasks --console=plain
```

--deps 생략 시 패키지 스크립트가 직접 내려받는다. 압축 해제 후 격리된 Python에서 세 함수, SQL, 시간대, SDK 요청 모델과 재시도 설정을 확인한다.
test_pipeline.reconstructed()는 실제 fixture를 기초로 재구성한 합성 28행이다. QA 18, FB_HISTORY 4, MSG 3, SESSION 3을 사용한다.
이 CSV를 verify_export.verify에 넣어 DuckDB로 SQL을 재실행했다. fixture와 동일한 시각을 적용하면 세 문서의 모든 필드가 일치한다.
Gate A1 원본 28행 CSV는 확보하지 못했다. 12월 20·21일 정기 배치는 각 날짜의 실제 Athena CSV를 사용해 검증했다.

### 세 함수 공통 설정

- 실행 역할은 `arn:aws:iam::202111353453:role/clfqa-dev-analytics-lambda-role`이다. 자격 증명은 SDK 기본 체인을 사용한다.
- AWS_REGION은 Lambda가 제공하는 ap-northeast-2를 확인한다. 직접 등록하지 않는다.
- `SCHEDULER_ROLE_ARN=arn:aws:iam::202111353453:role/clfqa-dev-analytics-scheduler-role`로 설정한다. 누락 시 ANALYTICS_012로 중단한다.
- 세 함수 모두 검증 후 `ANALYTICS_PUBLISH=true`로 전환했다. 정확히 true인 경우에만 게시한다. 시작 시 mode를 고정하고 Result 설정 불일치 시 중단한다. 게시 대상은 테스트 계정을 포함한 모든 적격 사용자다.
  **false도 실제 호출하면 Export, 상태 쓰기, 예약, Glue 변경, Athena 비용이 발생한다.** 검증 모드의 COMPLETED는 결과 검증 성공이며 latest.json을 생성하지 않는다.
- 계정 202111353453, 버킷 clfqa-dev-analytics-asbg4, 테이블 clfqa-dev-qa, Glue clfqa_dev_analytics.qa_export, Workgroup clfqa-dev-analytics는 pipeline/core.py의 dev 전용 고정값이다. ECS의 ANALYTICS_S3_BUCKET은 읽지 않는다.
- SDK standard 모드 최초 포함 최대 3회, 연결 2초, 읽기 5초. 함수 Timeout을 바꿀 때 lease도 함께 검토한다.

## 예약과 상태 전이

정기 예약 `clfqa-dev-analytics-daily`는 default 그룹에서 ENABLED다. `cron(0 3 * * ? *)`, Asia/Seoul 매일 03시, FlexibleTimeWindow OFF, 대상 clfqa-dev-analytics-start다. 아래 복구 예약과 동일한 Scheduler 실행 역할을 사용한다. MaximumEventAgeInSeconds 180, MaximumRetryAttempts 3, ActionAfterCompletion NONE이며 DLQ는 없다. 입력은 다음과 같다.

```json
{"eventType":"ANALYTICS_BATCH_START","scheduledAt":"<aws.scheduler.scheduled-time>"}
```

2026-12-18T18:00:00Z는 KST 기준 analytics-20261219이다. 최초 scheduledAt을 UTC로 고정한다.
Check 입력은 `{"eventType":"ANALYTICS_BATCH_CHECK","batchId":"analytics-20261219"}`이다.
Result 입력은 이번 구현에서 정의한 내부 계약 `{"eventType":"ANALYTICS_BATCH_RESULT","batchId":"analytics-20261219"}`이다.
후속 호출은 default 그룹의 UTC at(), 약 60초 후, OFF, ActionAfterCompletion DELETE로 예약한다.
[Scheduler 정밀도는 60초](https://docs.aws.amazon.com/scheduler/latest/UserGuide/schedule-types.html)이며 전달 지연은 단계 제한 시간을 연장하지 않는다.
이름은 clfqa-dev-{batchId}-{start 또는 check 또는 result}-{sequence}다. 계획을 먼저 기록하고 이름 해시를 ClientToken으로 쓴다. 충돌 시 GetSchedule로 활성 상태, 시각, 대상, 역할, 입력, DELETE, OFF와 RetryPolicy를 대조한다. 기존 정책이 다른 예약은 덮어쓰지 않는다.

### INT-005 내부 복구 점검 추가

기존 Check를 호출하는 복구 예약은 ENABLED다. 실제 대상, 입력, 주기와 전달 정책을 확인했다.

|항목|값|
|---|---|
|이름 / 그룹|clfqa-dev-analytics-recovery-check / default|
|주기|rate(2 minutes), UTC, FlexibleTimeWindow OFF, ActionAfterCompletion NONE|
|대상|arn:aws:lambda:ap-northeast-2:202111353453:function:clfqa-dev-analytics-check|
|입력|예정 시각과 batchId 없이 `{"eventType":"ANALYTICS_BATCH_RECOVERY_CHECK"}`|
|실행 역할|arn:aws:iam::202111353453:role/clfqa-dev-analytics-scheduler-role|
|복구 반복 예약의 전달 정책|MaximumRetryAttempts 3, MaximumEventAgeInSeconds 180|
|후속 일회성 예약의 코드 설정|MaximumRetryAttempts 3, MaximumEventAgeInSeconds 180. 충돌 시 GetSchedule 응답에도 동일한 기준 적용|

SDK는 API 호출당 최초 포함 최대 3회다. [Scheduler 전달](https://docs.aws.amazon.com/scheduler/latest/APIReference/API_RetryPolicy.html)은 최초 이후 최대 3회이며 이벤트 수명 내에서만 시도한다. Lambda 수락 후 [비동기 함수 오류](https://docs.aws.amazon.com/lambda/latest/dg/invocation-async-error-handling.html)는 기본 추가 2회로 배포 시 실제 설정을 확인한다. Lease 경합으로 정상 반환하면 함수 오류 재시도에 의존할 수 없다. 점검은 전달 실패 원인을 단정하지 않고 저장된 진행 상태로 판단한다.

- Check는 KST 당일과 직전 7일 키 및 Glue 잠금 소유자를 직접 읽는다. Start도 신규 Export와 예약 성공 후 전날 및 잠금 소유자를 별도로 확인한다. 소유자는 날짜 제한이 없다. 날짜별 키 부재는 건너뛰며 소유 상태 누락과 읽기 실패는 오류로 기록한다. 상태 자체가 생성되지 않은 정기 시작 누락은 운영 감시가 경고한다. 자동 시작하지 않으므로 원인 조사 후 원래 scheduledAt 재전달 여부를 판단한다.
- 종료 상태, 유효 Lease(75초 또는 Result 330초), 예정 시각 +180초까지의 예약을 보호한다. 예약과 Lease가 모두 없으면 마지막 갱신 후 180초를 기다린다. ETag로 복구 권한을 확보한 실행만 약 60초 후 초기화는 원래 scheduledAt으로 Start, Export와 쿼리는 Check, 처리는 Result를 예약한다. 동일 배치의 게시 모드는 유지한다. 무진행 복구 예약 3회 소진 후 ANALYTICS_012로 종료한다.
- 2분 주기는 예정 시각 이후 통상 4~6분 내 재호출을 목표로 한다. Lease, 실제 전달 지연과 함수 잔여 시간에 따라 더 늦어질 수 있다. Export 60분과 Athena 10분은 연장하지 않는다. ID 유실 시 제한 내 동일 토큰으로 복구한다. 만료 후 종료 불명 쿼리는 잠금을 유지한다.
- PROCESSING은 분할 실행을 허용한다. 사용자별 진행 저장이 30분간 없거나 쿼리 시작부터 7일이 경과하면 다음 판정에서 ANALYTICS_011로 닫는다. 30분은 300초 실행 여러 회와 전달 지연을 고려한 초기 기준이며 7일은 CSV 보존 한계다.
- 하루 720회, 30일 21,600회 추가 호출과 통상 회당 S3 GET 9회, 로그 및 장애 시 추가 예약 비용이 발생한다. 별도 함수나 테이블은 추가하지 않는다.
- 실제 호출 누락 복구는 별도 통합 검증 대상이다. 진행 중인 게시 배치의 모드를 변경하지 않는다. 검증 시 복구 예약 1건, 중복 차단, 종료 상태와 기존 결과 보호를 대조한다. 반복 점검을 꺼도 이미 생성된 일회성 호출은 남는다.

1. INITIALIZING에서 PITR 활성 여부와 하한을 확인한다. snapshotAt은 scheduledAt과 LatestRestorableDateTime 중 이른 시각이다. exportRequest에 UUIDv5 토큰, 시각, TableArn, 버킷과 prefix, FULL_EXPORT, DYNAMODB_JSON을 먼저 저장한다.
2. EXPORT_IN_PROGRESS에서 exportArn으로 DescribeExport를 반복 예약한다. exportStartedAt부터 60분 제한이다. ARN이 유실되면 동일 토큰과 요청을 재사용한다. 1시간 이후 재요청을 막고 8시간 이후 ListExports 첫 25건 내 토큰을 대조한다. 발견해도 제한 시간이 지났으므로 ARN만 기록하고 실패한다. 미발견 시 운영자가 추가 이력을 확인한다.
3. 완료 정보와 경로를 확인한 뒤 전역 잠금을 얻는다. Glue의 기존 비파티션 외부 테이블 설정과 SerDe를 보존하고 Location만 `s3://clfqa-dev-analytics-asbg4/raw/snapshots/AWSDynamoDB/{ExportId}/data/`로 바꿔 재확인한다. 잠금 경합은 배치 시작 70분까지 재예약한다.
4. QUERY_IN_PROGRESS에서 AwsDataCatalog와 기존 extract.sql 한 건을 사용한다. 저장소에 별도 01~12 운영 SQL 세트는 없다. 데이터 기준은 해당 Export이며 현재 날짜를 SQL에 사용하지 않는다. SQL 해시와 SHA-256(batchId + ":extract") 토큰을 저장해 ID 유실 시 동일 요청을 복구한다. 결과 재사용은 끈다. queryStartedAt부터 10분 이내 성공해야 한다. 만료 시 실행 중인 쿼리는 StopQueryExecution 후 다시 확인한다. 실패·취소·지연 결과는 게시하지 않는다.
5. PROCESSING에서 `athena-output/{QueryExecutionId}.csv`에 해당하는 반환 경로를 S3로 읽는다. 버킷, prefix, 파일명, 헤더, ETag, 사용자 정렬을 확인한다. 32 MiB 초과는 중단한다. A1 build()가 QA#만 집계하고 snapshotAt의 KST 당일 포함 7일, 피드백, 정규화 태그 반복, 가중치 재조정, 취약 개념과 추천을 계산한다. 기존 SQL과 계산식은 변경하지 않았다.
6. INT-006 필드, 시간, 사용자 ID, 기본 도메인과 정렬을 검증한다. 검증 모드에서도 기존 결과를 조회한다. 게시 시 최신 객체를 다시 읽고 동일하거나 더 최신인 경우 CURRENT로 유지한다. 기존 결과가 사라지면 재생성하지 않는다. 신규 QA 사용자의 확인된 NoSuchKey 404에만 최초 생성을 허용한다. 403과 손상 문서는 실패로 남긴다. 충돌 시 최대 3회 재비교 후 최종 재조회한다.
7. 대상 없음 또는 모두 성공하면 COMPLETED, 일부 실패는 PARTIAL_FAILED, 전원 실패나 복구 불가 오류는 FAILED다. 종료 상태를 다시 처리하지 않는다. Start 중복은 SKIPPED를 반환한다.

### 상태와 복구

- Export ARN을 저장하지 못하고 FAILED가 된 경우에도 점검 범위 안에서 요청 시작 8시간 후 동일 토큰으로 이력을 대조한다. 첫 25건에서 찾으면 exportArn을 연결하고 export_linked를 기록한다. 찾지 못하면 export_review를 기록하고 운영자가 추가 이력을 확인한다. 대조 완료 시 exportCheckedAt을 조건부 저장하며 실패 상태와 종료 시각은 유지한다. Export 재요청, 예약, 게시를 수행하지 않는다.
- Result 재개 시 목록 조회 자체가 실패하면 중단한다. 정상 목록에서 기존 키가 사라졌다면 완료한 사용자는 건너뛰고 미처리 사용자만 ANALYTICS_010으로 기록한다. PUT 응답 유실 시 해당 객체를 재조회해 유효한 동일 또는 최신 스냅샷만 CURRENT로 집계한다. 시각 비교는 소수점 이하 9자리까지 보존한다.
- 사용자마다 누적 상태를 다시 쓰므로 대상 증가에 따라 누적 전송량이 제곱에 비례해 증가할 수 있다. 분할 체크포인트 전환 전 처리량과 전송량을 측정하고 중단 후 재개, 중복 집계 방지 및 기존 상태 호환성을 검증한다.

- `batch-state/{batchId}.json`에 batchId, scheduledAt, snapshotAt, status, mode, startedAt, updatedAt, revision, lease, exportRequest, exportArn, exportStartedAt, dataLocation, queryToken, sqlHash, submitted, queryStartedAt, queryExecutionIds, catalogSafe, outputKey, csvTag, analyzedAt, schedule(name/target/at/confirmed), sequence, checks, lastCheckedAt, recoveryCount, attempts, errorCode, reason, targetCount, users, processedUserCount, failedUserCount, completedAt을 단계별로 추가한다.
- 상태, 잠금, 결과의 최초 PUT은 If-None-Match *, 갱신은 읽은 ETag의 If-Match다. 충돌 시 재조회한다. 이전 작업자의 상태를 강제 병합하지 않는다. lease는 invocation별 UUID와 만료 시각이며 75초 또는 Result 330초다. 함수 최대 실행 시간보다 15초 또는 30초 길게 두었다.
- `batch-state/_qa_export.lock.json`은 owner와 nonce를 저장한다. 쿼리가 Lambda보다 오래 실행되므로 lease 만료만으로 해제하지 않는다. catalogSafe 또는 실패 배치의 모든 저장된 쿼리 종료 확인 후 인계한다. ID 불명·응답 유실 시 기존 배치부터 복구한다. 복구 불가 시 수동으로 Athena 실행 이력과 종료를 확인하고 관리자와 조건부 잠금 복구를 협의한다. 다른 도구의 Glue 변경은 이 잠금으로 막을 수 없으므로 작업 중 금지한다.
- users는 sub 해시별 VALIDATED/SAVED/CURRENT 또는 오류 코드다. 사용자마다 저장하며 여유 시간이 35초 미만이면 다음 Result를 예약한다. 재시작 시 CSV를 다시 읽고 완료 항목을 건너뛴다. 게시 직후 중단돼도 동일 시각 재게시를 막는다. 대상 수가 늘면 상태 전체 재쓰기 비용과 CSV 메모리, 첫 순회 시간을 측정한다.
- 오류 접두사는 ANALYTICS_이며 005 이벤트, 006 PITR·Export 요청, 007 Export 확인·만료, 008 Glue·Athena, 009 생성·검증, 010 게시, 011 상태, 012 예약이다. 재시도 가능 오류는 상태 저장 후 함수 오류를 반환한다. 비동기 함수 오류 재시도 2회를 확인한다. 연속 3회 실패 시 기록 가능한 경우 FAILED로 닫는다. S3 자체 장애로 기록할 수 없으면 로그와 마지막 저장 상태를 대조한다.
- 상태 사본을 보호된 경로에 받아 `python analytics/inspect_batch.py <상태파일>`로 확인한다. 대기 지시와 최신 상태를 확인하고 전달 로그 대조 후 안내된 이벤트만 재전달한다. 복구 점검 이벤트는 여러 날짜에 영향을 준다. 종료 배치는 초기화하지 않는다.
- CloudWatch에서 recovery_detected, recovery_scheduled, recovery_failed, recovery_conflict, recovery_deferred, previous_recovery_failed, lock_review를 batchId로 추적한다. scheduleName, scheduleTarget, scheduleAt, scheduleConfirmed, scheduleSequence, leaseUntil, lastCheckedAt, recoveryReason을 대조한다. [Scheduler 지표](https://docs.aws.amazon.com/scheduler/latest/UserGuide/monitoring-cloudwatch.html)의 InvocationDroppedCount, TargetErrorCount와 Lambda Errors, Throttles, AsyncEventsDropped, 점검 호출 공백도 감시한다. default 그룹 지표만으로 개별 배치의 전달 성공을 판정할 수 없다.

### 실행권과 시간 제한

상태 쓰기 직전 소유자와 만료 시각을 검사하고 ETag 조건을 사용한다. Export, 예약, Glue 갱신과 Athena 제출 직전에는 상태를 다시 읽는다.
Glue 변경 및 쿼리 제출은 lock 소유 배치도 확인한다. catalogSafe 확인 없이 정상 해제를 시도하면 차단한다.
사용자 PUT 직전에는 상태 ETag와 소유자, 25초 이상 남은 lease를 확인한다. 상태 충돌은 사용자 결과 재시도와 분리한다.
S3의 두 객체에 걸친 원자적 검사는 지원되지 않는다. 이미 전송된 요청은 만료로 철회할 수 없다. 함수 제한 시간을 lease보다 짧게 유지하고 실행 중 상태나 잠금을 수동 변경하지 않는다.
Start가 20초 미만이면 초기화 작업 전 재시도하며 Check는 Export 완료 후 새 쿼리 시작 전 20초 미만이면 다시 예약한다. Result는 CSV 읽기 및 사용자 처리 전 35초 미만이면 이어서 실행한다. 단일 대용량 사용자나 AWS 지연으로 강제 종료되면 lease 만료 후 복구한다.

### 사용자 선택과 삭제 경계

저장·피드백 담당자와 확정한 [ERD 정책](erd-spec.md)에 따라 [PR #45 후속 과제](https://github.com/dwu-ASBG-4th-3team/aws-study-mcp/pull/45#discussion_r4966244609)를 반영했다. 전체 기록 일괄 삭제와 회원 탈퇴는 범위에서 제외한다. 별도 사용자 테이블, tombstone, dataGeneration은 추가하지 않는다. 삭제 전에 만들어진 스냅샷은 일시적으로 이전 QA를 포함할 수 있다.

1. 완료된 전체 Export의 ItemCount를 exportItemCount로 저장한다. 현 ERD는 모든 항목의 PK가 USER#로 시작한다. SQL이 반환한 전체 행 수와 대조하고 헤더, 행 구조, 키 순서, SK 유형 및 QA 표시를 확인한다. QA 외의 행과 테스트 계정도 수량 대조에는 포함한다. 새 PK 또는 SK 유형을 도입한다면 SQL과 검증기를 함께 검토한다. 수량 불일치나 누락은 게시 전에 중단한다. 이 검사는 내용이 다른 동일 건수 입력까지 증명하지 않는다.
2. Result가 S3 ListObjectsV2로 results/users/를 조회한다. IsTruncated가 참이면 NextContinuationToken을 전달하며 모든 페이지를 읽기 전에 게시하지 않는다. 조회 실패, 불완전한 페이지 또는 반복 토큰은 ANALYTICS_010으로 재시도한다. 정확한 results/users/{userId}/latest.json 경로만 후보에 넣는다.
3. 활성 QA 또는 저장 성공 이력이 확인된 사용자와 경로 후보를 중복 제거한다. test-analytics-01, test-analytics-02, test-analytics-empty는 정확한 ID로 양쪽에서 제외한다. roster와 priorOwners에는 각각 전체 후보와 기존 객체 소유자의 해시만 저장한다. 최초 명단 확정 시 Result의 UTC 시각을 analyzedAt으로 고정한다. 재개 시 CSV ETag 및 기존 소유자 누락을 확인하고 고정 명단 밖 신규 사용자는 다음 배치로 넘긴다. targetCount에는 검증 실패 후보도 포함된다.
4. 목록의 각 기존 JSON을 읽어 경로의 userId와 INT-006 계약을 검증한다. 손상, 권한 오류, ID 불일치, 목록 조회 후 소실은 해당 사용자 실패로 집계하며 결과를 만들거나 바꾸지 않는다. 다른 사용자 처리는 계속한다. 저장 직전에도 snapshotAt과 ETag를 다시 확인한다.

|상황|처리|
|---|---|
|활성 QA 존재|세션 유무에 관계없이 남은 QA만 집계한다. 일부 삭제는 다음 정상 배치에 반영한다.|
|활성 QA 없음, 유효한 기존 결과 있음|파티션 전체가 사라져도 build([], snapshotAt, analyzedAt, previous_users=[uid])로 기본 도메인 4개와 빈 목록을 생성한다. REST-006·007은 analysisAvailable=true다.|
|저장 성공 이력만 존재|기존 객체가 없어도 동일한 0건 생성 규칙을 적용한다. 이력 행은 학습 지표에 합산하지 않는다.|
|일반 SESSION, MSG, 선점 IDEM만 존재|저장 여부를 증명하지 못한다. 기존 결과도 없으면 미생성을 유지한다.|
|최초 분석 전 모든 QA 삭제|유효한 이력이 확인되면 0건이다. 이력도 없거나 분석 입력으로 확인할 수 없으면 미생성이다.|
|검증 전용|동일하게 선정·생성·검증하되 사용자 결과 PUT과 DELETE는 수행하지 않는다.|

### 저장 성공 이력 판정 근거

- [DynamoDbQaRepository.writeRating](../src/main/java/com/asbg/awsstudymcp/qa/DynamoDbQaRepository.java)에서 QA 갱신과 FB 저장은 같은 트랜잭션이다. FB#{qaId}#{timestamp}와 qa_id, created_at이 일치하고 QA ID가 ULID이며 UTC 평가 시각이 snapshotAt 이내인 경우만 인정한다.
- [IdempotencyItem](../src/main/java/com/asbg/awsstudymcp/idempotency/IdempotencyItem.java)과 [DynamoDbAskStudyPersistence](../src/main/java/com/asbg/awsstudymcp/qa/DynamoDbAskStudyPersistence.java)에서 선점에는 QA ID가 없고 성공 시 QA와 결과 키를 함께 저장한다. IDEM은 유효한 단일 qaId 또는 일괄 qaIds의 첫 ULID가 있어야 한다. TTL로 삭제되면 이 근거도 사라진다.
- [DynamoDbRecordedStudyPersistence](../src/main/java/com/asbg/awsstudymcp/qa/DynamoDbRecordedStudyPersistence.java)에서 세션 체크포인트, QA, 일괄 키를 한 트랜잭션으로 쓴다. SESSION은 세션 ID와 lastRecordedMessageId가 모두 ULID일 때만 인정한다.
- A1 extract.sql의 전체 행과 정렬은 Export 건수 대조에 필요하다. Result가 사용자 선정을 맡는다. Check는 기존 GetTable 응답의 item 구조에 lastRecordedMessageId의 S 또는 qaIds의 L 배열 내부 S가 호환될 때만 해당 SELECT 열을 덧붙인다. Glue 스키마는 변경하지 않는다. 실제 열 노출 여부는 배포 시 확인한다. historyColumns, baseSqlHash, sqlHash를 저장해 제출 재시도와 CSV 헤더 검증에 같은 열을 사용한다.

## 권한 확인표

김서영 담당자의 전달 범위는 PITR·Export, S3 원본과 결과, Glue 조회, Athena 실행과 결과 조회, 로그 기록이다. 정책 원문과 실효 권한은 확인하지 않았다. 아래의 요청 항목은 전달 범위에서 명시되지 않아 포함 여부를 묻고 빠진 경우에만 추가한다. 리소스 약자는 다음과 같이 치환한다.

- R = ap-northeast-2, A = 202111353453
- T = arn:aws:dynamodb:R:A:table/clfqa-dev-qa
- B = arn:aws:s3:::clfqa-dev-analytics-asbg4
- G = arn:aws:glue:R:A, W = arn:aws:athena:R:A:workgroup/clfqa-dev-analytics
- S = arn:aws:scheduler:R:A:schedule/default
- L = arn:aws:logs:R:A:log-group:/aws/lambda/clfqa-dev-analytics-{start,check,result} (각각 3개로 전개)

|구분|Action|Resource|
|---|---|---|
|전달 범위 확인|dynamodb:DescribeContinuousBackups, dynamodb:ExportTableToPointInTime|T|
|확인 및 요청|dynamodb:DescribeExport / dynamodb:ListExports|T/export/* / T (TableArn 지정)|
|Export 확인|s3:PutObject, s3:PutObjectAcl, s3:AbortMultipartUpload, s3:GetObject|B/raw/snapshots/*|
|버킷 확인|s3:GetBucketLocation, s3:ListBucket, s3:ListBucketMultipartUploads|B|
|결과 확인|s3:GetObject, s3:PutObject, s3:AbortMultipartUpload, s3:ListMultipartUploadParts|B/athena-output/*|
|요청|s3:GetObject, s3:PutObject|B/batch-state/* (잠금 포함)|
|검증부터 필요|s3:GetObject|arn:aws:s3:::clfqa-dev-analytics-asbg4/results/users/*/latest.json|
|게시 시 필요|s3:PutObject|arn:aws:s3:::clfqa-dev-analytics-asbg4/results/users/*/latest.json|
|검증부터 필요|s3:ListBucket|arn:aws:s3:::clfqa-dev-analytics-asbg4, s3:prefix = results/users/|
|전달 범위 확인|glue:GetDatabase|G:catalog, G:database/clfqa_dev_analytics|
|조회 확인 및 갱신 요청|glue:GetTable, glue:UpdateTable|G:catalog, G:database/clfqa_dev_analytics, G:table/clfqa_dev_analytics/qa_export|
|실행·조회 확인 및 중지 요청|athena:StartQueryExecution, athena:GetQueryExecution, athena:StopQueryExecution|W|
|요청|scheduler:CreateSchedule, scheduler:GetSchedule|S/clfqa-dev-analytics-*-check-*, S/clfqa-dev-analytics-*-result-*, S/clfqa-dev-analytics-*-start-*|
|요청|iam:PassRole|확정된 Scheduler 실행 역할 ARN만 허용하고 iam:PassedToService를 scheduler.amazonaws.com으로 제한|
|로그 확인|logs:CreateLogGroup / logs:CreateLogStream, logs:PutLogEvents|L (미리 생성하면 생성 불필요) / L:log-stream:*|

[Export 권한](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataExport_Requesting.html)과 [S3 조건부 쓰기](https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-writes.html)를 확인한다. IfMatch 등은 PutObject 헤더다. ListBucket 제한 시 미존재 GET이 403으로 바뀌지 않는지 테스트한다. bucket policy, SCP, permission boundary, Lake Formation, SSE-KMS 사용 시 실제 키의 kms:Decrypt 및 kms:GenerateDataKey와 키 정책도 확인한다.
CSV는 S3 GetObject로 읽으므로 athena:GetQueryResults는 호출하지 않는다. 예약 자동 삭제 방식으로 scheduler:DeleteSchedule도 호출하지 않는다. Lambda 실행 역할은 후속 함수를 직접 호출하지 않는다.

Scheduler 실행 역할은 scheduler.amazonaws.com 신뢰, aws:SourceAccount=202111353453, aws:SourceArn=arn:aws:scheduler:ap-northeast-2:202111353453:schedule-group/default로 제한한다. lambda:InvokeFunction은 arn:aws:lambda:ap-northeast-2:202111353453:function:clfqa-dev-analytics- 뒤에 start, check, result를 붙인 세 ARN만 허용한다. 정기 예약을 만드는 배포 주체의 PassRole도 따로 확인한다.

AWS 리소스 수준 권한 근거는 [DynamoDB](https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazondynamodb.html), [S3](https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazons3.html), [Glue](https://docs.aws.amazon.com/service-authorization/latest/reference/list_awsglue.html), [Athena](https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonathena.html), [Scheduler](https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazoneventbridgescheduler.html), [IAM](https://docs.aws.amazon.com/service-authorization/latest/reference/list_awsidentityandaccessmanagementiam.html), [Lambda](https://docs.aws.amazon.com/service-authorization/latest/reference/list_awslambda.html), [Logs](https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazoncloudwatchlogs.html)를 참조한다.

위 표는 실행 역할에 필요한 권한이다. 실제 게시와 Check의 사용자 결과 조회가 성공했다. 정책 전체나 강제 취소·장애 복구 등 미실행 경로의 실효 권한은 확인하지 않았다.

- ListObjectsV2에는 버킷 ARN B의 s3:ListBucket이 필요하다. 기존 권한이 results/users/ 요청을 허용하면 별도 Action 추가는 필요 없다. 다른 prefix만 허용한다면 범위를 추가한다. 미존재 객체 GET의 404 판별과 배치 상태·잠금 접근은 별도 확인한다. 검증 전용 단계에도 기존 latest.json GetObject가 필요하다.
- 검증 전용 단계에는 사용자 결과 PutObject를 부여하지 않아도 된다. 상태와 잠금, Athena 출력, Export 원본 권한은 필요하다. 어떤 단계도 사용자 결과 DeleteObject를 호출하지 않는다.
- Scheduler 실행 역할은 예약된 대상 호출을 담당한다. 분석 Lambda의 iam:PassRole 대상과 구분하여 배포 주체가 Lambda 실행 역할을 전달할 권한도 확인한다.
- ECS Task Role은 B/results/users/*/latest.json의 s3:GetObject와 B의 s3:ListBucket을 확인했다. 2026-12-18에 누락된 s3:ListBucket 추가 후 [Gate A2 배포 환경 검증 12건](analytics-api.md#gate-a2-실제-배포-환경-검증)이 통과했다. Lambda 실행 역할의 권한은 별도 확인 대상이다. SSE-KMS면 해당 키의 kms:Decrypt도 확인한다. ECS에는 배치 상태, Glue, Scheduler 또는 결과 쓰기 권한이 필요하지 않다. 403은 미생성으로 처리하지 않는다.

## 2026-12-19 AWS 실행 기록

운영 담당자가 확인한 첫 Dry-run이다. 오전 03:00 KST 스냅샷과 오후 실제 실행 시각을 구분한다.

|항목|관측값|
|---|---|
|배치 / 종료 상태|analytics-20261219 / COMPLETED / mode=validate|
|실행 구간(KST)|14:16:43 ~ 14:22:39, 5분 56초|
|Export / Athena|28개 항목 / 3,121 Bytes 스캔|
|사용자|targetCount=0, processedUserCount=0, validatedUserCount=0, publishedUserCount=0, failedUserCount=0|
|복구 및 정리|recoveryCount=0, errorCode=null, lease=null, schedule=null, catalogSafe=true, Glue 전역 잠금 owner=null|

Start의 Export 요청, S3 배치 상태 저장, 일회성 예약으로 연결된 Check, Glue Location 변경, Athena 실행, Result 종료와 잠금 해제까지 확인했다. 기존 fixture 사용자 3명은 제외되고 실제 QA는 오후에 생성됐다. 기존 테스트 결과 3개는 유지됐다. 이 검증 배치에서는 대상이 없어 사용자별 게시를 수행하지 않았다.

## 저장 경로 대조

2026-12-22 확인한 dev `5730afa` 기준이다. 아래 Java 경로는 `src/main/java/com/asbg/awsstudymcp/` 기준이며 테스트는 같은 패키지의 `src/test/java/`에 있다. 이 버전에는 22일 배치 이후 병합된 웹 요약 변경(#75)도 있으므로 이번 배치로 그 변경의 운영 동작까지 입증할 수 없다.

|진입점|저장 및 분석 필드|운영 판정|
|---|---|---|
|MCP `save_qa` · `mcp/QaTools.saveQa`|영역을 생략하면 `qa/QaService.save`가 UNCLASSIFIED를 사용한다. tags를 저장하지만 primaryTag를 직접 설정하지 않는다. `qa/DynamoDbQaRepository.save` 또는 키 사용 시 `saveIfKeyUnused`로 단건 저장한다.|PASS · 단건 이력과 연결된 4건 모두 질문 수에 포함됐다. 네 건 모두 primaryTag가 없어 태그별 반복 집계에서는 제외됐다.|
|MCP `ask_study` · `mcp/StudyTools.askStudy`|도구 활성화 시 `study/DefaultAskStudyService.askStudy` → `qa/DynamoDbAskStudyPersistence.save` 및 `toItem`으로 생성한 답변·분류·대표 태그를 자동 저장한다. 키 사용 시 완료 이력에 questionHash와 qaId를 함께 기록한다.|PARTIAL · 코드와 로컬 저장 테스트는 확인했다. 20~22일 원본에서 완료 이력과 같은 사용자의 활성 QA를 직접 연결하지 못했다.|
|웹 REST-015 · `POST /api/sessions/{sessionId}/records`|겉으로 보이는 세션 대화는 MSG다. `study/RecordStudyController.save` → `study/RecordStudyService.save/prepare/summarize` → `qa/DynamoDbRecordedStudyPersistence.save/write/toItem`이 요약 QA에 sessionId·domain·primaryTag 등을 설정하고 QA 목록·체크포인트·일괄 키를 한 트랜잭션으로 저장한다.|PASS · 일괄 저장 이력으로 6건을 확인했다. 웹 기록 저장 API 경로까지의 판정이며 요청을 보낸 브라우저나 대시보드 화면은 미확인이다.|

세 경로 모두 `auth/CognitoCurrentUserProvider.currentUserId()`의 인증된 sub를 사용한다. `qa/QaItem.create`와 `common/Keys`가 PK `USER#{sub}`, SK `QA#{qaId}`, userId, qaId, domain, createdAt을 설정한다. SK 접두사로 유형을 식별한다. 미평가 QA는 latestFeedback이 없을 수 있고 `DynamoDbQaRepository.updateRating`이 최신 평가를 갱신한다. `analytics/extract.sql`은 USER# 행을 읽어 QA#만 활성으로 표시한다. `pipeline/results.py`의 `targets`와 `build_results.py`의 `build`는 QA#만 질문 수에 넣는다. source나 세션 존재 여부로 필터링하지 않는다. FB·IDEM·SESSION은 조건에 따라 저장 이력으로만 쓰며 MSG는 질문으로 세지 않는다.

**실제 대조 방법** — 22일 Export 90건(QA 28, FB 18, SESSION 17, MSG 16, IDEM 11)과 CSV 90행에서 QA 키 28개가 일치했다. fixture QA 18건을 제외한 운영 QA 10건을 사용자별로 다시 계산했다. 빈 결과 보유자를 포함한 대상 10명의 상태가 모두 SAVED였고 같은 snapshotAt·analyzedAt으로 재계산한 JSON 10개가 S3와 모두 일치했다. 사용자 수와 질문 수는 별도 집계다.

저장 경로는 `idempotency/IdempotencyItem` 생성 메서드와 21·22일 Export의 동일 사용자·QA 키를 대조했다. 21일 `forSingle` 형식(단일 qaId, questionHash 없음) 4건이 22일에도 남았다. `forBatch`의 qaIds와 sessionId가 함께 일치한 22일 5건에 21일 이력으로 추가 확인한 1건을 합쳤다. 중복은 제외했다. `forAskResult`는 단일 qaId 외에 questionHash를 남긴다. source나 SESSION만으로 호출 경로를 추정하지 않았다. 키 미사용 또는 TTL 만료 시 이 방식으로 모든 기록의 출처를 복원할 수는 없다.

**로컬 근거** — `McpUserIsolationTest.concurrentSavesStayWithTheirOwnUser`, `QaServiceTest.saveStoresMcpDefaults`, `WebStudyIntegrationTest`의 메시지 저장·기록 생성·MCP 재시도 사례와 `StudyStorageContractIntegrationTest`의 단일 재시도·일괄 저장·체크포인트 충돌 테스트를 확인했다. [PR #69](https://github.com/dwu-ASBG-4th-3team/aws-study-mcp/pull/69)의 DynamoDB Local 3건 및 웹·저장 연동 18건은 운영 호출 수에 포함하지 않는다.

### WEB_ANSWER 입력 호환성

[PR #68](https://github.com/dwu-ASBG-4th-3team/aws-study-mcp/pull/68)의 `fb8926a`에서 웹 답변 저장·취소 간 충돌을 제어하는 마커를 추가했다. `message/DynamoDbMessageRepository.save`는 requestId가 있을 때, `cancelAnswer`는 취소 시 `answerMarker`를 쓴다. PK는 `USER#{sub}`, SK는 `WEB_ANSWER#{sessionId}#{requestId}`다. cancelled는 BOOL(답변 저장 false, 취소 true), expiresAt은 현재 시각에서 86,400초 뒤의 epoch 초(N)다.

기존 SQL은 USER# 파티션의 이 행도 반환한다. 운영 Result의 입력 검증기는 모의 단일 행에서 `ANALYTICS_009 / invalid_export_row`로 게시 전 전체 처리를 중단했다. 22일 원본 90행에는 마커가 없어서 영향을 받지 않았다.

- 로컬 `analytics/pipeline/results.py`의 `export_users`는 서버 생성 세션 ULID와 Java UUID.toString()의 소문자 하이픈 표기를 모두 만족하는 키만 추가로 허용한다. SQL에 없는 cancelled·expiresAt 값은 CSV에서 검증하지 않는다.
- 정렬·중복·활성 QA 표시·총건수 검증을 유지한다. 마커는 전체 행 수에 포함하고 저장 이력과 QA 집계에서 제외한다. 기존 S3 보유자와 유효 저장 이력에 따른 0건 갱신은 유지한다. 알 수 없는 유형과 잘못된 키는 계속 거부한다.
- 합성 입력 6개 테스트를 추가했다. 22일 실제 CSV 90행과 여기에 합성 마커 3행을 더한 93행을 메모리에서 비교했다. 기존 QA 사용자, 활성 QA 0건 사용자, 신규 마커 전용 사용자를 포함했다. 대상은 동일했고 두 입력 모두 기존 S3 결과 10개(정상 0건 3개 포함)와 재계산 JSON이 전부 일치했다.
- 22일 로컬 Python 111건, 기존 Start·Check와 새 Result 조합 112건(반복 점검 1건 포함, 중복 합산 금지), Ruff 정적·포맷 검사 통과. Java는 변경이 없어 전체 테스트를 다시 실행하지 않았다.

**Result 배포 확인** — 2026-12-22 15:57:05 KST(AWS LastModified)에 `clfqa-dev-analytics-result`만 교체했다. 15:58 조회에서 세 함수 모두 Active / Successful이었다. Result의 CodeSha256은 상단 표의 로컬 ZIP과 일치했고 ZIP 내 results.py도 작업본과 일치했다. Start·Check 해시와 세 함수의 실행 설정·역할·환경변수를 유지했다. `handlers.advance`에서 RESULT만 `generate`를 실행하고 Check 감시가 참조하는 PREFIX·EXCLUDED는 그대로다.

교체 후 22일 배치는 COMPLETED, SAVED 10건, 실패·복구 0건이었다. 상태 객체는 03:06:21 이후 수정되지 않았다. 운영 결과 10개 모두 기존 snapshotAt·analyzedAt을 유지했고 Glue 잠금·Lease·후속 예약은 해제 상태였다. 일일·복구 예약은 모두 ENABLED였다. 15:58 조회 시 경보 7개는 OK, 공용 scheduler-errors는 교체 전 15:50:49부터 ALARM이었다. 이 경보는 인덱싱 담당자에게 별도 확인 요청한 공용 그룹 이슈다.

16:00:53 KST까지 Check 자연 호출 2회(15:58:26, 16:00:26) 모두 정상 REPORT를 확인했다. 16시 publication_audit에서 10명 전원을 검사했고 missing, stale, invalid, unavailable, unverified가 모두 0이었다. Result의 배포 후 실행 기록은 없었다.

**다음 자연 배치** — 12월 23일 03시 이후 실제 마커 존재 여부, Export 건수와 CSV 행 수, invalid_export_row 발생 여부, 대상·게시·실패 수 및 정상 0건 유지 여부를 대조한다. 완료 후 정시 검사에서 누락·미갱신을 확인한다. 복구 Scheduler는 Check만 직접 호출하므로 Check의 정상 종료가 수정된 Result의 실행 증빙은 아니다. 마커가 없으면 실제 입력 호환성은 미검증으로 남긴다.

**Result 배포 및 롤백 절차**

1. 배치 상태 파일과 일회성 Scheduler를 확인한다. 진행 중인 배치가 종료되고 실행 중이거나 예약된 Result 호출이 없는 시점에 교체한다.
2. 후속 예약은 함수 버전을 고정하지 않는다. 특히 `PROCESSING` 중 일부 사용자에게 게시한 뒤 구버전이 후속 호출을 받으면, 진행도를 확인하기 전에 CSV를 다시 검증하면서 마커를 거부해 `ANALYTICS_009 / invalid_export_row`로 배치가 `FAILED`가 될 수 있다.
3. 긴급 복원에도 `WEB_ANSWER`를 지원하는 검증된 Result ZIP만 사용한다. 상단의 구버전은 이후 마커가 포함된 배치도 처리할 수 없다. 호환 버전이 없으면 구버전 복원을 보류한다.
4. 부분 게시 후 `FAILED`로 종료되면 호환 버전을 재배포해도 Check가 해당 배치를 자동 재개하지 않는다. 이미 게시한 결과는 유지되며 나머지 사용자는 이전 결과가 남거나 결과가 없을 수 있다. 배치별 게시 기록과 S3 결과의 `snapshotAt`을 대조해 영향을 파악하고 다음 정상 배치에서 갱신 여부를 확인한다.

## 정기 publish 검증 (2026-12-20~22 KST)

|실제 측정 항목|analytics-20261220|analytics-20261221|analytics-20261222|
|---|---:|---:|---:|
|snapshotAt (KST)|02:55:38.766|02:55:38.826|02:55:38.939|
|실행 구간 (KST)|03:00:37.083~03:09:32.307|03:00:37.160~03:06:37.070|03:00:37.167~03:06:20.775|
|처리 시간|535.224초|359.910초|343.608초|
|Export 항목 수 / 소요 시간|52건 / 294.384초|71건 / 122.921초|90건 / 126.773초|
|Athena 실행 / 스캔|758ms / 5,657B|644ms / 8,423B|682ms / 12,699B|
|게시 성공 / 대상|2/2|7/7|10/10|
|실패 / 복구 횟수|0 / 0|0 / 0|0 / 0|
|종료 상태|COMPLETED|COMPLETED|COMPLETED|

정기 publish 3/3회 완료, 누적 Export 213건, Athena 스캔 26,779 Bytes, 게시 19/19건(100%), 실패 0건이다. 게시 수는 날짜별 합계로 같은 사용자를 여러 날 포함한다. startedAt부터 completedAt까지 평균 약 6분 53초이며 날짜별 데이터와 예약 대기가 달라 성능 최적화 효과로 해석하지 않는다.

20·21일은 Check 교체 전, 22일은 최종 교체 후 실행됐다. 22일 scheduledAt은 03:00:00, analyzedAt은 03:06:18.987 KST였다. processedUserCount=10, errorCode=null, catalogSafe=true, lease와 schedule은 null이었고 Glue 잠금도 해제됐다. 표의 시간은 각 서비스 응답 기준이다. 22일 Athena 전체 682ms 중 엔진 실행은 556ms였다. Scheduler 확인 대기를 포함한 Export·쿼리 단계는 각각 177.363초와 64.898초였다.

### 테스트 계정의 데이터 변화

두 날짜의 Export 원본과 Athena CSV를 비교했다. 20일은 첫 게시와 REST-006·007 조회를 확인했다. 이전 latest.json은 버전 관리가 없어 CSV에서 재계산했다. 21일은 해당 계정의 CSV 재계산 결과와 실제 latest.json 전체가 일치했다.

|항목|12월 20일|12월 21일|
|---|---:|---:|
|전체 / 최근 QA|4 / 4|4 / 4|
|SECURITY / CONCEPTS|4 / 0|3 / 1|
|SECURITY 평가 / 이해 / 혼동|3 / 1 / 2|2 / 2 / 0|
|SECURITY 이해율 / 혼동률|33.33% / 50%|100% / 0%|
|전체 반복 수 / 태그 보유 수 / 반복률|3 / 4 / 75%|2 / 4 / 50%|
|SECURITY 복습 점수 / 우선순위|62.5 / HIGH|null / INSUFFICIENT_DATA|
|추천 질문 수|3|1|

- 한 QA의 피드백이 CONFUSED에서 UNDERSTOOD로 바뀌었고 물리 삭제한 QA는 다음 Export와 집계에서 빠졌다. 삭제된 세션의 저장 QA와 피드백은 유지됐다.
- 신규 CONCEPTS QA의 실제 primaryTag는 `amazon s3`였다. 기존 질문과 같은 세션임을 확인했으나 특정 메시지 ID와의 직접 연결은 확인하지 못했다. SESSION·MSG 자체는 두 날짜 모두 활성 QA 집계에서 제외됐다.
- 21일 SECURITY의 평가 수가 3건 미만이어서 점수는 null이다. 취약 개념 iam은 유지되고 미평가 질문 1건만 WEAK_TOPIC으로 추천됐다.

### 12월 21일 마지막 QA 삭제 직후 (Postman)

QA 1·3·4·5의 DELETE는 모두 HTTP 200, deleted=true였고 개별 GET은 모두 HTTP 404, QA_001이었다. GET /api/qa는 HTTP 200, items=[], nextCursor=null로 활성 QA 0건을 확인했다.

일 단위 스냅샷 정책에 따라 두 분석 API의 analyzedAt은 `2026-12-20T18:06:35.979Z`로 유지됐다. REST-006은 HTTP 200(80ms), totalQuestions=4, recentQuestions=4였다. REST-007은 HTTP 200(76ms), taggedQuestionCount=4, totalRepeatCount=2, repeatRate=50.00이었다.

### 12월 22일 마지막 QA 삭제 반영

활성 QA만으로 대상을 정하면 마지막 물리 삭제 후 이전 결과가 남을 수 있다. `results.targets()`는 Export의 활성 QA·유효 저장 이력 사용자와 기존 S3 결과 보유자를 합친다. 활성 QA가 없는 경우에도 `build_results.build(previous_users=...)`로 빈 결과를 만든다.

테스트 계정은 22일 Export와 CSV 모두 QA 0건이었고 priorOwners와 roster에 포함돼 SAVED로 종료했다. 유효한 FB 이력도 4건 남아 있었다. S3 목록만으로 대상을 복원하는 상황은 로컬 Mock으로 검증했다.

총 질문 4→0, 최근 질문 0, 기본 4개 도메인 유지, 반복 0건, 반복률·복습 점수 null, 우선순위 INSUFFICIENT_DATA, 취약 개념·추천·반복 목록은 모두 비었다. [REST-006·007 Postman 3건](analytics-api.md#12월-22일-자동-게시-결과-조회)에서 S3와 같은 analyzedAt 및 analysisAvailable=true를 확인했다.

processedUserCount는 검증 성공, 신규 저장, 기존 최신본 유지의 합이다. 각각 validatedUserCount, publishedUserCount, currentUserCount로 나눠 본다. publishedUserCount는 저장 응답을 확인한 건수다. 응답 유실 후 동일 결과를 확인하면 CURRENT로 기록될 수 있다. 검증 배치가 종료되면 같은 날짜의 설정을 바꿔도 재게시되지 않는다. 상태 삭제로 우회하지 않는다.

## CloudWatch 및 SNS 운영 현황

### 12월 22일 관측과 공용 그룹 경보

- 03:00~13:28 KST에 Start 1/1, Check 317/317, Result 1/1로 총 319/319회 정상 REPORT를 확인했다. Check 중 배치 후속 확인 3회, 2분 복구 점검 314회로 대상 314개 구간 모두 호출 기록이 있었다. 확인된 분석 Lambda 오류와 Check Throttles는 0건이었다.
- 04~13시 정시 검사 10회에 매회 10명씩 누적 100건을 확인했다(동일 사용자 반복 포함). missing, stale, invalid, unavailable, unverified가 모두 0이었다. 정상 0건 결과도 오탐이 없었다.
- 13:30 KST 기준 경보 8개 중 7개 OK, scheduler-errors는 ALARM이었다. 00:00~13:28에 AWS/Scheduler의 ScheduleGroup=default에서 InvocationDroppedCount와 TargetErrorCount가 각각 28건이었다. 동일 실패가 두 지표에 잡힐 수 있어 합산하지 않는다.
- 매시 19분·49분 및 13시 유실 시각이 인덱싱 republish·verify-vectors 예약과 일치해 담당자에게 확인을 요청했다. 공용 지표만으로 실패한 개별 예약이나 IAM 원인을 확정할 수 없다. 분석 배치 게시 실패는 없었다. 향후 분석 전용 그룹 분리를 검토한다. 그룹과 경보 설정은 유지했다.

### 검증 범위와 이전 테스트 기록

12월 21일 머지 전 Python 105건, 기존 Start·Result와 최종 Check 혼합 실행 106건 통과(중복 포함, 합산하지 않음). Java 518건 통과(분석 API 39건 포함), 외부 연동 8건 생략, Ruff 정적·포맷 검사 통과. 최신 dev 전체 재실행 수치와 구분한다. 실제 장애 주입은 수행하지 않았다. 아래 21일 정상 전환 메일과 22일 공용 그룹 ALARM 이력은 서로 다른 증빙이다.

구조화 로그의 batchId, stage, status, startedAt/endedAt, exportMs, queryMs, scannedBytes, targetCount, processedUserCount, failedUserCount, errorCode, attempts, recoveryCount, duplicate, mode를 사용한다. 단계별로 값이 있을 때 기록하며 시간은 상태 확인 지연을 포함한다. 질문, 답변, 결과 본문, 토큰, 사용자 ID는 출력하지 않는다.

로그 그룹은 `/aws/lambda/clfqa-dev-analytics-{start,check,result}` 세 곳이며 보존 기간은 각각 7일이다. 각 그룹에 FAILED와 PARTIAL_FAILED용 지표 필터를 하나씩 생성했다(기존 6개). JSON action과 status를 사용하고 동일한 실패 유형을 CLFQA/Analytics의 공통 지표로 합산한다.

|경보|Namespace / 지표|
|---|---|
|clfqa-dev-analytics-start-errors|AWS/Lambda Errors · Start|
|clfqa-dev-analytics-check-errors|AWS/Lambda Errors · Check|
|clfqa-dev-analytics-result-errors|AWS/Lambda Errors · Result|
|clfqa-dev-analytics-batch-failed|CLFQA/Analytics BatchFailed|
|clfqa-dev-analytics-batch-partial-failed|CLFQA/Analytics BatchPartialFailed|
|clfqa-dev-analytics-scheduler-errors|AWS/Scheduler InvocationDroppedCount · ScheduleGroup=default|

- 기존 6개 경보는 Sum, 5분, 1 이상, 1/1, 결측 notBreaching이다. 실패 필터는 action=end와 status를 함께 본다. 중복 종료 로그가 있을 수 있어 batchId와 duplicate를 함께 확인한다.
- Scheduler 경보는 default 그룹 전체를 감시하므로 다른 예약의 호출 유실도 포함한다. 경보 OK만으로 정상 게시를 판단하지 않는다.

### Gate B·C 운영 감시 실측 (2026-12-21 KST)

기존 2분 복구 예약과 Check를 재사용했다. Lambda와 Scheduler 추가 없이 필터 1개와 경보 2개를 추가해 분석 필터 총 7개, 경보 총 8개가 됐다. 14:01 기준 경보 8개 모두 OK이며 작업이 활성화돼 있었다.

- 13:31:37 배포 후 14:01:22까지 자연 호출 15회 모두 END·REPORT를 확인했다. Errors, Throttles, Timeout, monitor_error, operations_anomaly, 불필요한 복구 예약은 각각 0건이었다.
- 14:00:26.412 시작, 14:00:26.918 결과 기록, 14:00:26.920 종료. 동일 호출의 Duration 508.09ms, Billed Duration 509ms, 최대 메모리 90/256MB였다. 일반 점검은 초기 호출을 제외한 8회 평균 263.98ms다. 정시 검사 1회와의 차이 244.11ms를 S3 단독 소요 시간으로 해석하지 않는다.
- 검사 전후 운영 결과 7개와 fixture 3개의 ETag·크기·수정 시각이 유지됐다. 배치 상태는 COMPLETED, 게시 성공 7명, 실패와 복구 0건이었다. 상태 갱신 시각은 그대로였고 Glue Lock owner, lease, schedule은 모두 null이었다.

```json
{"batchId":"analytics-20261221","action":"operations_checked","reason":"publication_audit","sampled":7,"successfulTargets":7,"missing":0,"stale":0,"invalid":0,"unavailable":0}
```

운영 이상 경보는 13:44:52, 호출 부족 경보는 13:47:05에 INSUFFICIENT_DATA에서 OK로 전환되고 SNS 작업도 각각 성공했다. 공용 주제에서 두 전환 시각에 해당하는 분 단위 지표 합계는 게시 2건, 전달 성공 4건, 실패 0건이었다. 구독 2개가 승인됐고 Gmail에서 `clfqa-dev-analytics-operations-anomaly`와 `clfqa-dev-analytics-check-low-invocations`의 OK 전환 이메일을 각각 확인했다.

**최종 배포 후 검증 (2026-12-21 15:01:56 KST 기준)**

14:58:27과 15:00:26 자연 호출 모두 정상 종료했다. Errors, Throttles, Timeout, monitor_error, operations_anomaly 및 불필요한 복구 예약은 각 0건이었다. 배치 COMPLETED, Glue Lock·Lease 해제 상태가 유지됐고 운영 결과 7개와 fixture 3개는 배포 후 수정되지 않았다. 지표 필터 7개와 경보 8개를 유지했고 경보는 모두 OK, 작업 활성 상태였다. 이 구간의 SNS 신규 게시 및 전달 실패 지표에는 데이터 포인트가 없었다.

15:00:26 정시 검사에서 다음 집계를 확인했다.

```json
{"batchId":"analytics-20261221","action":"operations_checked","reason":"publication_audit","sampled":7,"successfulTargets":7,"missing":0,"stale":0,"invalid":0,"unavailable":0,"unverified":0}
```

Duration 529.39ms, Billed Duration 530ms, 최대 메모리 90/256MB였다. 최초 배포본의 14시 검사보다 21.30ms 길었으나 각 1회 측정으로 성능 차이를 일반화할 수 없다.

**검증 범위** — AWS에서는 정상 호출과 게시 결과 검사를 확인했다. 배치 미생성·지연, 결과 누락·미갱신·손상, S3 오류, 부분 실패 시 기존 결과 보호, Lease 만료 복구, 중복 실행 및 오래된 snapshotAt 덮어쓰기 방지는 로컬 Mock으로 검증했다. 공용 환경 보호를 위해 장애를 강제 재현하지 않았다. 장애에 따른 실제 ALARM 전환, 대규모 사용자 부하 및 웹 통합은 미검증이다.

#### 판정 기준

**CodeRabbit 리뷰 반영 (12월 21일 최종 Check 배포본)**

복구를 수행했거나 복구 오류가 있는 정시 호출은 `audit_deferred`를 기록하고 추가 S3 표본 조회를 생략한다. 다음 정시 구간에 정상 점검을 재개하며 별도 예약은 만들지 않는다. 일반 점검과 표본 검사는 여전히 같은 Lambda에서 실행된다.

최대 25명 중 목록 4페이지 상한에 도달해도 이미 찾은 객체는 남은 시간 내 검사한다. 목록 뒤쪽이라 확인하지 못했거나 객체 조회 시간 부족으로 남은 대상은 `unverified`로 집계하고 `sampled`와 `missing`에서 제외한다. 아래 분기는 표본 집계까지 진행한 경우에 적용한다. AWS에서 정상 완료를 확인했고 미확인·혼합 이상과 검사 연기는 로컬 Mock으로 검증했다.

| 집계 결과 | action | 기존 운영 이상 필터 |
|---|---|---|
| missing, stale, invalid, unavailable 중 하나 이상 발생 (미확인 동반 포함) | operations_anomaly | 일치 |
| 미확인만 존재 (전원 미확인 포함) | audit_incomplete | 불일치, 검사 미완료 |
| 이상과 미확인 모두 없음 | operations_checked | 불일치, 검사 완료 |

필터 `{ $.action = "operations_anomaly" }`는 action만 본다. 미확인이 있으면 reason은 혼합 이상에서도 `audit_incomplete`이며 나머지 집계의 reason은 `publication_audit`이다. 목록 조회 전 잔여 시간 35초 미만, 목록 형식 오류, 4 MiB 초과 객체로 집계 전 중단하면 기존대로 action은 `operations_anomaly`, reason은 `audit_incomplete`다.

미완료 전용 경보는 없다. Check 로그 그룹에서 CloudWatch Logs Insights로 여러 정시 구간을 비교한다.

```text
fields @timestamp, batchId, action, reason, sampled, successfulTargets, unverified, missing, stale, invalid, unavailable
| filter action in ["audit_incomplete", "audit_deferred"] or reason = "audit_incomplete"
| sort @timestamp desc
```

반복 시 목록 범위와 REPORT 실행 시간을 확인한다. 같은 Lambda의 제한 시간을 공유하므로 느린 S3 응답으로 시간 초과가 가능하다. 복구 우선 연기나 목록 상한이 반복되면 일부 대상은 계속 미확인 상태로 남을 수 있다. 다음 정시에는 해당 시간대 표본으로 재개하며 이전 표본의 재검사는 보장하지 않는다.

Check의 `ANALYTICS_BATCH_RECOVERY_CHECK`가 기존 복구 순회를 마친 뒤 `pipeline/monitor.py`를 호출한다. Start의 전날 점검이나 일반 후속 Check에서는 실행하지 않는다. 복구 시 읽은 당일 상태를 사용하므로 같은 순회에서 상태가 바뀌면 다음 점검에서 반영된다. 경고는 실행권, 재시도, 종료 상태, 게시 모드에 영향을 주지 않는다. 기존 복구 오류도 그대로 전달한다.

| KST 기준 | 판정과 대응 |
|---|---|
| 첫 정기 실행일 2026-12-20 이후 매일 03:10부터 | 당일 키가 NoSuchKey와 HTTP 404로 확인될 때만 `batch_missing`. 접근 거부, 일시 오류, 상태 파싱 실패 또는 점검 시간 부족은 `state_unavailable`. daily 예약과 Start 로그, S3 접근을 각각 확인한다. |
| 04:30부터 | 당일 상태가 COMPLETED, FAILED, PARTIAL_FAILED 이외이면 `batch_delayed`. 마지막 진행 시각, 예약, Lease와 Athena 상태를 점검한다. 04:30은 운영 경고이며 Export 60분, Athena 10분 등 기존 제한은 그대로다. |
| 03:10 이후 매 점검 | publish의 COMPLETED·PARTIAL_FAILED에 대해 고정 대상 해시 목록과 users 키, SAVED·CURRENT·오류 건수 및 상태를 대조한다. 누락·불일치는 `publication_mismatch`. FAILED는 기존 경보가 담당한다. validate는 게시 검증에서 제외한다. |
| 04:00~23:00 매시 00분 이상 02분 미만 | 복구 오류가 없고 성공 사용자가 있으면 실제 결과를 표본 점검한다. `publication_audit`의 sampled, successfulTargets, missing, stale, invalid, unavailable 건수를 확인한다. 목록 오류는 `audit_unavailable`, 범위·시간 한도는 `audit_incomplete`, 예상하지 못한 감시 예외는 `monitor_error`다. |

일정은 KST 날짜 기준이다. 자정이 지나면 전날 미생성 경고를 반복하지 않는다. 점검 중 날짜가 바뀌면 관측을 건너뛴다. 첫 실행일은 FIRST_DAILY 상수다. 예약을 의도적으로 중단해도 미생성 경고는 발생할 수 있다.

신규 사용자와 기존 사용자 모두 SAVED 또는 CURRENT가 성공이다. 더 최신이거나 같은 snapshotAt도 인정한다. QA가 0건인 정상 JSON도 동일하게 검증한다. QA 이력이나 기존 결과가 없어 대상이 아닌 사용자는 검사하지 않는다. 처리 실패 사용자의 이전 문서는 정상적으로 보존될 수 있으므로 PARTIAL_FAILED 경보에서 확인하고 성공 표본에서는 제외한다. 대상이 0명이면 S3 추가 조회가 없다. 원천에서 대상 자체가 누락된 경우에는 고정 목록만으로 판별할 수 없다.

상태에 사용자 ID 원문이 없어 `results/users/` 목록에서 경로와 해시를 대조한다. 테스트 fixture를 제외하고 날짜·시간에 따라 정렬한 해시 최대 25개를 순환한다. 목록 최대 4페이지, 요청 전 남은 시간 35초 이상, 목록상 객체당 4 MiB 이하로 제한한다. 이 제한은 감시 전용이다. 목록이 불완전하면 미존재로 판정하지 않는다. 실제 GET 결과의 사용자 일치, JSON 계약과 snapshotAt을 확인한다. 새 로그는 batchId·사유·건수 중심이며 사용자 ID, 해시, 객체 경로와 본문을 남기지 않는다.

이 검사는 시점별 표본이다. 예약 지연으로 관측 구간을 놓치거나 중복 조회할 수 있다. 대규모 목록, 늦은 종료, 샘플 외 사용자, 감시 직후 변경은 누락될 수 있다. 조회 직전의 시간 확인은 네트워크 지연이나 강제 종료를 완전히 방지하지 못한다. 성공 로그 `operations_checked`가 없으면 표본 검증 성공으로 기록하지 않는다. 별도 승인된 읽기 전용 대조 시 해당 날짜의 전체 성공 대상과 실제 객체를 비교한다.

#### CloudWatch 콘솔 설정

Check 로그 그룹 `/aws/lambda/clfqa-dev-analytics-check`의 필터 `clfqa-dev-analytics-operations-anomaly`는 `{ $.action = "operations_anomaly" }`와 일치하면 CLFQA/Analytics의 OperationsAnomaly에 1 Count를 기록한다. 기본값과 Dimension은 없다.

분석 경보 8개 모두 ALARM과 OK 작업에 기존 SNS 주제 `clfqa-dev-alerts`를 연결했다. 아래 두 경보는 각각 EvaluationPeriods=1, DatapointsToAlarm=1이다. 호출 부족 경보의 유일한 차원은 FunctionName=clfqa-dev-analytics-check다.

| 경보 이름 | 지표·통계 | 주기 및 조건 | 평가 | 결측 |
|---|---|---|---|---|
| clfqa-dev-analytics-operations-anomaly | CLFQA/Analytics OperationsAnomaly Sum | 300초, 1 이상 | 1/1 | notBreaching |
| clfqa-dev-analytics-check-low-invocations | AWS/Lambda Invocations Sum | 600초, 3 미만 | 1/1 | breaching |

정상 10분 약 5회 중 0~2회면 호출 부족으로 판단한다. CloudWatch의 추가 과거 데이터 평가와 지표 수집 지연으로 정확히 10분 후 통지가 보장되지는 않는다. Check Lambda 전체 Invocations를 사용해 일반 Check·재시도도 합산되므로 복구 예약 중단을 완전히 식별할 수 없다. 호출 부족 시 예약 ENABLED, 이벤트, Errors, Throttles와 실제 복구 로그를 대조한다.

동일 이상은 2분마다 기록될 수 있다. Sum은 고유 배치 수가 아니다. 경보가 ALARM을 유지하는 동안 매 로그마다 SNS가 발송되지는 않는다. 서로 다른 원인이 한 경보에 합쳐질 수 있고, 시간별 표본 이상은 다음 결측 구간에 OK로 돌아갔다가 반복 통지될 수 있다. OK 전환만으로 복구를 판단하지 않는다. Logs에서 batchId와 reason별로 확인한다.

#### 권한·비용·배포와 롤백

- Lambda 실행 역할의 기존 `s3:ListBucket`(arn:aws:s3:::clfqa-dev-analytics-asbg4, prefix `results/users/`)과 `s3:GetObject`(같은 버킷의 `results/users/*/latest.json` 및 `batch-state/*`) 및 로그 기록 권한을 재사용한다. Check와 Result의 실행 역할이 동일하며 실제 표본 조회가 성공했다. Lambda의 PutMetricData나 sns:Publish 권한은 필요 없다.
- 운영자는 신규 필터에 logs:PutMetricFilter, 신규 경보에 cloudwatch:PutMetricAlarm, 코드 교체에 lambda:UpdateFunctionCode가 필요하다. 롤백 시 cloudwatch:DeleteAlarms, logs:DeleteMetricFilter가 필요하다. 기존 SNS 정책이 새 경보 ARN의 CloudWatch 발송을 허용하는지 확인한다.
- 서울 리전 일반 요금 기준 지표 1개 월 $0.30과 표준 경보 2개 각 $0.10으로 월 약 $0.50으로 추정한다. 실제 청구액은 확인하지 않았다. 무료 사용량·세금 제외. 기존 예약 외 추가 정기 호출은 없다. 30일, 매시간 1회씩 20개 구간 모두 실행 시 최대 LIST 2,400회와 GET 15,000회로 계산한다. 재시도, 중복 호출, S3 요청, 로그 수집, Lambda 추가 실행 시간 및 SNS 전달 비용은 별도다. [공식 요금](https://aws.amazon.com/cloudwatch/pricing/)
- 배포 전 기존 Check ZIP·CodeSha256·설정을 보존한다. 별도 출력 경로에서 공통 패키지를 빌드하여 monitor.py와 세 Handler를 검증한다. 정기 처리 시간대를 피해 Check만 교체해도 된다. 기존 Start의 전날 점검과 Result에는 변경이 필요 없다. 새 패키지에는 recovery.py와 monitor.py를 함께 포함한다.
- 필터와 경보를 적용하고 자연 발생한 복구 호출, 정상 표본 로그, 잔여 실행 시간, Errors 및 경보 상태를 확인한다. 다음 정기 실행에서 배치와 결과를 대조한다. 강제 실패·수동 호출은 필요 없다.
- 최종 수정분만 되돌릴 때는 Check에 최초 감시 버전 ZIP을 복원하고 해시와 자연 호출을 확인한다. 기존 경보와 필터를 유지한다. 감시 기능 전체를 철회할 때만 별도로 신규 경보 2개와 필터 1개 제거를 검토한다.
