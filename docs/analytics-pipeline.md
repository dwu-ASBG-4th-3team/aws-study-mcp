# Gate A3 정기 학습 분석

로컬 구현 및 검증 단계다. AWS 배포, 정기 예약 활성화와 운영 게시를 보류한다.
[Gate A1 분석 근거](../analytics/README.md) · [INT-006과 REST 계약](analytics-api.md) · [삭제 정책](erd-spec.md)

## AWS 콘솔 사전 점검

아래는 담당자가 콘솔에서 확인해 전달한 서울 리전(ap-northeast-2) 설정이다. 이번 로컬 작업에서는 실환경을 호출하거나 변경하지 않았다.

|서비스|확인된 구성|
|---|---|
|DynamoDB|clfqa-dev-qa, PITR 활성, 복구 기간 35일|
|S3|clfqa-dev-analytics-asbg4, SSE-S3, 버전 관리 비활성, 퍼블릭 액세스 차단 활성, 버킷 정책 없음, Bucket owner enforced, 객체 잠금 비활성|
|Lifecycle|raw/snapshots/ 및 athena-output/ 7일, results/users/ 및 batch-state/ 자동 만료 규칙 없음|
|Glue|clfqa_dev_analytics.qa_export, JSON, 파티션 없음, org.apache.hadoop.mapred.TextInputFormat, org.apache.hadoop.hive.ql.io.HiveIgnoreKeyTextOutputFormat, org.openx.data.jsonserde.JsonSerDe, case.insensitive=true|
|Athena|clfqa-dev-analytics 활성, 엔진 3, 클라이언트 설정 재정의 활성, s3://clfqa-dev-analytics-asbg4/athena-output/ 강제, 쿼리당 100MB 스캔 제한, CloudWatch 지표 게시 활성|
|CloudWatch|기존 경보 7개 유지. 분석 전용 경보는 없으며 Lambda 배포 후 별도 구성 예정|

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

세 함수에 같은 `build/analytics/analytics-lambda.zip`을 업로드하고 각각 핸들러를 지정한다.
루트는 pipeline/, extract.sql, build_results.py 및 SDK 의존성이다. 테스트와 사용자 fixture는 제외한다.
저장소 루트 PowerShell에서 다음과 같이 재현한다. build/a3-deps는 비어 있는 디렉터리에서 준비한다.

```powershell
python -m pip install --no-compile --only-binary=:all: --platform manylinux2014_x86_64 --python-version 3.13 --target build/a3-deps -r analytics/requirements.txt
$env:PYTHONPATH='build/a3-deps'
python -B -m unittest discover -s analytics
python -B analytics/package_lambda.py --deps build/a3-deps
$env:GEMINI_API_KEY=''
$env:RUN_GEMINI_SMOKE='false'
.\gradlew.bat build --rerun-tasks --console=plain
```

--deps 생략 시 패키지 스크립트가 직접 내려받는다. 압축 해제 후 격리된 Python에서 세 함수, SQL, 시간대, SDK 요청 모델과 재시도 설정을 확인한다.
test_pipeline.reconstructed()는 실제 fixture를 기초로 재구성한 합성 28행이다. QA 18, FB_HISTORY 4, MSG 3, SESSION 3을 사용한다.
이 CSV를 verify_export.verify에 넣어 DuckDB로 SQL을 재실행했다. fixture와 동일한 시각을 적용하면 세 문서의 모든 필드가 일치한다.
원본 Athena CSV는 이번 작업에서 확보하지 못했다. 원본 확보 후 DuckDB가 있는 환경에서 `python analytics/verify_export.py <CSV경로>`로 재검증한다.

### 세 함수 공통 설정

- 실행 역할은 `arn:aws:iam::202111353453:role/clfqa-dev-analytics-lambda-role`이다. 자격 증명은 SDK 기본 체인을 사용한다.
- AWS_REGION은 Lambda가 제공하는 ap-northeast-2를 확인한다. 직접 등록하지 않는다.
- `SCHEDULER_ROLE_ARN=arn:aws:iam::202111353453:role/clfqa-dev-analytics-scheduler-role`로 설정한다. 누락 시 ANALYTICS_012로 중단한다.
- ANALYTICS_PUBLISH=false를 유지한다. 정확히 true인 경우에만 게시한다. 시작 시 mode를 고정하고 Result 설정 불일치 시 중단한다.
  **false도 실제 호출하면 Export, 상태 쓰기, 예약, Glue 변경, Athena 비용이 발생한다.** 검증 모드의 COMPLETED는 결과 검증 성공이며 latest.json을 생성하지 않는다.
- 계정 202111353453, 버킷 clfqa-dev-analytics-asbg4, 테이블 clfqa-dev-qa, Glue clfqa_dev_analytics.qa_export, Workgroup clfqa-dev-analytics는 pipeline/core.py의 dev 전용 고정값이다. ECS의 ANALYTICS_S3_BUCKET은 읽지 않는다.
- SDK standard 모드 최초 포함 최대 3회, 연결 2초, 읽기 5초. 함수 Timeout을 바꿀 때 lease도 함께 검토한다.

## 예약과 상태 전이

default 그룹, cron(0 3 * * ? *), Asia/Seoul 매일 03시, Flexible time window OFF, 대상 start. 정기 입력은 다음과 같다.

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

기존 세 함수와 정기 Start 설정을 유지한다. 콘솔에서 다음 반복 예약 1개를 **비활성** 상태로 준비한다. 현재 로컬 구현만 완료했다.

|항목|값|
|---|---|
|이름 / 그룹|clfqa-dev-analytics-recovery-check / default|
|주기 / 시간대|rate(2 minutes) / UTC, FlexibleTimeWindow OFF, 종료 후 동작 NONE|
|대상|arn:aws:lambda:ap-northeast-2:202111353453:function:clfqa-dev-analytics-check|
|입력|예정 시각과 batchId 없이 `{"eventType":"ANALYTICS_BATCH_RECOVERY_CHECK"}`|
|실행 역할|arn:aws:iam::202111353453:role/clfqa-dev-analytics-scheduler-role|
|반복 점검 및 일회성 전달 정책|MaximumRetryAttempts 3, MaximumEventAgeInSeconds 180|

SDK는 API 호출당 최초 포함 최대 3회다. [Scheduler 전달](https://docs.aws.amazon.com/scheduler/latest/APIReference/API_RetryPolicy.html)은 최초 이후 최대 3회이며 이벤트 수명 내에서만 시도한다. Lambda 수락 후 [비동기 함수 오류](https://docs.aws.amazon.com/lambda/latest/dg/invocation-async-error-handling.html)는 기본 추가 2회로 배포 시 실제 설정을 확인한다. Lease 경합으로 정상 반환하면 함수 오류 재시도에 의존할 수 없다. 점검은 전달 실패 원인을 단정하지 않고 저장된 진행 상태로 판단한다.

- Check는 KST 당일과 직전 7일 키 및 Glue 잠금 소유자를 직접 읽는다. Start도 신규 Export와 예약 성공 후 전날 및 잠금 소유자를 별도로 확인한다. 소유자는 날짜 제한이 없다. 날짜별 키 부재는 건너뛰며 소유 상태 누락과 읽기 실패는 오류로 기록한다. 상태 자체가 생성되지 않은 정기 시작 누락은 별도 경보와 원래 scheduledAt 재전달이 필요하다.
- 종료 상태, 유효 Lease(75초 또는 Result 330초), 예정 시각 +180초까지의 예약을 보호한다. 예약과 Lease가 모두 없으면 마지막 갱신 후 180초를 기다린다. ETag로 복구 권한을 확보한 실행만 약 60초 후 초기화는 원래 scheduledAt으로 Start, Export와 쿼리는 Check, 처리는 Result를 예약한다. 동일 배치의 게시 모드는 유지한다. 무진행 복구 예약 3회 소진 후 ANALYTICS_012로 종료한다.
- 2분 주기는 예정 시각 이후 통상 4~6분 내 재호출을 목표로 한다. Lease, 실제 전달 지연과 함수 잔여 시간에 따라 더 늦어질 수 있다. Export 60분과 Athena 10분은 연장하지 않는다. ID 유실 시 제한 내 동일 토큰으로 복구한다. 만료 후 종료 불명 쿼리는 잠금을 유지한다.
- PROCESSING은 분할 실행을 허용한다. 사용자별 진행 저장이 30분간 없거나 쿼리 시작부터 7일이 경과하면 다음 판정에서 ANALYTICS_011로 닫는다. 30분은 300초 실행 여러 회와 전달 지연을 고려한 초기 기준이며 7일은 CSV 보존 한계다.
- 하루 720회, 30일 21,600회 추가 호출과 통상 회당 S3 GET 9회, 로그 및 장애 시 추가 예약 비용이 발생한다. 별도 함수나 테이블은 추가하지 않는다.
- 권한과 기존 진행 배치의 게시 모드를 확인한 뒤 세 함수의 ANALYTICS_PUBLISH=false 환경에서 수동 점검한다. 검증 배치 누락 상황에서 복구 예약 1건, 중복 차단, 종료 및 latest.json 불변을 확인한다. 승인 후 반복 점검을 켜고 로그를 확인한 뒤 정기 Start를 활성화한다. 점검을 꺼도 이미 생성된 일회성 호출은 남는다.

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

위 표는 분석 Lambda 실행 역할 기준이다. AWS 서비스 접근에 필요한 IAM 실효 권한은 확인 대기 중이다.

- ListObjectsV2에는 버킷 ARN B의 s3:ListBucket이 필요하다. 기존 권한이 results/users/ 요청을 허용하면 별도 Action 추가는 필요 없다. 다른 prefix만 허용한다면 범위를 추가한다. 미존재 객체 GET의 404 판별과 배치 상태·잠금 접근은 별도 확인한다. 검증 전용 단계에도 기존 latest.json GetObject가 필요하다.
- 검증 전용 단계에는 사용자 결과 PutObject를 부여하지 않아도 된다. 상태와 잠금, Athena 출력, Export 원본 권한은 필요하다. 어떤 단계도 사용자 결과 DeleteObject를 호출하지 않는다.
- Scheduler 실행 역할은 예약된 대상 호출을 담당한다. 분석 Lambda의 iam:PassRole 대상과 구분하여 배포 주체가 Lambda 실행 역할을 전달할 권한도 확인한다.
- ECS Task Role은 B/results/users/*/latest.json의 s3:GetObject와 B의 s3:ListBucket을 확인했다. 2026-12-18에 누락된 s3:ListBucket 추가 후 [Gate A2 배포 환경 검증 12건](analytics-api.md#gate-a2-실제-배포-환경-검증)이 통과했다. Lambda 실행 역할의 권한은 별도 확인 대상이다. SSE-KMS면 해당 키의 kms:Decrypt도 확인한다. ECS에는 배치 상태, Glue, Scheduler 또는 결과 쓰기 권한이 필요하지 않다. 403은 미생성으로 처리하지 않는다.

## 배포 전 결정과 콘솔 검증 순서

1. Scheduler 실행 역할과 세 함수 호출 권한은 담당자가 확인했다. Lambda IAM 실효 권한과 배포 주체 PassRole은 별도 확인한다. 반복 예약 생성 주체는 scheduler:CreateSchedule 대상 S/clfqa-dev-analytics-recovery-check 및 Scheduler 역할 전달 권한을 확인한다. 활성화 시 scheduler:UpdateSchedule도 확인한다. 상태는 개별 GetObject로 조회하므로 목록 열거용 prefix 추가는 없다. 미생성 키가 403으로 반환되면 빈 날짜로 처리하지 않으므로 버킷 ListBucket 조건과 실제 미존재 응답을 점검한다.
2. ⑦ 웹·배포 경로 담당자와 Start, Check, Result Lambda 모두 VPC 미연결로 확정했다. 세 함수에 별도 VPC, Subnet, Security Group을 지정하지 않는다. AWS 서비스 접근에 필요한 권한은 위 표에 따라 실행 역할에 설정한다.
3. 기존 테이블과 Workgroup 설정이 사전 점검과 동일한지 확인하고 다른 실행자의 Glue 변경을 막는다. 원본 및 결과 CSV에 질문이 포함되므로 7일 내 복구를 우선한다. 스캔 한도 초과 시 Athena 실패로 처리하며 기존 결과를 보존한다.
4. 별도 승인 후 동일 ZIP과 각 핸들러를 설정하고 게시를 끈다. 정기 예약은 비활성으로 유지한다. 테스트일의 상태와 기존 예약이 없는지 확인하고 실제 유효한 scheduledAt으로 Start를 한 번 호출한다. 이 작업은 실제 비용과 Glue 변경을 수반한다. Export ID, data/ 경로, 예약 생성·삭제, 쿼리 ID와 출력 CSV, VALIDATED 수, 기존 latest.json 불변을 대조한다. 동일 이벤트 재전달 시 중복 실행도 확인한다.
5. 별도 승인 후 다른 날짜에 전용 검증 계정으로 게시를 검증한다. 기존 제외 대상 3개는 변경하지 않는다. 마지막 QA 삭제 후 0건과 최초 미생성, ECS Task Role 조회 권한 및 REST-006·007을 확인한다. 검증 모드 종료 배치를 게시 모드로 재활용하지 않는다. 운영 승인 후에만 정기 실행을 활성화한다.

6. 배포 후 파이프라인이 정상 실행되는지 검증하고 결과를 ⑦ 웹·배포 경로 담당자에게 공유한다.

### 승인 후 수동 검증의 성공 기준

테스트할 KST 날짜의 정기 예약이 없고 상태 파일도 없는지 확인한다. 모든 함수 설정을 false로 확인한다. Lambda 콘솔에서 Start 입력의 scheduledAt 자리에는 Scheduler 템플릿 대신 PITR 범위 내 실제 UTC 시각을 넣는다.

|단계|확인할 증거|
|---|---|
|Start|EXPORT_IN_PROGRESS, 확정된 snapshotAt, exportArn 1개, schedule.confirmed=true|
|Check|단일 Export의 data/ 경로, QUERY_IN_PROGRESS, 쿼리 ID 1개, 결과 재사용 꺼짐, 스캔량 확인|
|Result|PROCESSING 이후 action=end, stage=RESULT, mode=validate, status=COMPLETED, validatedUserCount=targetCount, failedUserCount=0, publishedUserCount=0|
|보호 검증|기존 latest.json ETag 및 버전 불변, 신규 사용자 객체 없음, 중복 Start 응답 SKIPPED|

processedUserCount는 검증 성공, 신규 저장, 기존 최신본 유지의 합이다. 각각 validatedUserCount, publishedUserCount, currentUserCount로 나눠 본다. publishedUserCount는 저장 응답을 확인한 건수다. 응답 유실 후 동일 결과를 확인하면 CURRENT로 기록될 수 있다. 검증 배치가 종료되면 같은 날짜의 설정을 바꿔도 재게시되지 않는다. 상태 삭제로 우회하지 않는다.

## CloudWatch 계획

구조화 로그의 batchId, stage, status, startedAt/endedAt, exportMs, queryMs, scannedBytes, targetCount, processedUserCount, failedUserCount, errorCode, attempts, recoveryCount, duplicate, mode를 사용한다. 단계별로 값이 있을 때 기록하며 시간은 상태 확인 지연을 포함한다. 질문, 답변, 결과 본문, 토큰, 사용자 ID는 출력하지 않는다.

- action=end의 FAILED와 PARTIAL_FAILED, reason=export_timeout 또는 query_timeout을 개별 지표로 만들고 1건 이상 경보한다.
- Lambda Errors, Throttles, Timeout 로그와 Duration이 설정의 90%를 넘는 경우를 감시한다. Scheduler TargetErrorCount, InvocationDroppedCount와 예약 만료 3분 후 진행 누락을 확인한다.
- 03시 KST 시작 누락, 04시 30분까지 미완료, 게시 모드에서 대상이 있는데 24시간 이상 정상 결과 미갱신을 감시한다. 이 기준은 초안이다. 실제 갱신 검증은 일일 상태와 S3 시각 대조가 필요하다. 전용 자동 감시와 알람 리소스는 구축하지 않았다.
