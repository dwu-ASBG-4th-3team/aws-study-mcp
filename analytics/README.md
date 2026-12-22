# Gate A 1단계 분석 결과 생성 및 검증

G0 SQL 원문은 확보하지 못했다. 이 디렉터리의 SQL과 Python은 실제 DynamoDB Export를 기준으로
재작성한 analytics_stage1_corrected.zip에서 가져왔다. API 계약은 [분석 API](../docs/analytics-api.md)를 따른다.

## 실행

1. clfqa_dev_analytics.qa_export가 완료된 단일 전체 Export의 데이터만 참조하는지 확인한다.
   여러 스냅샷이 섞이면 물리 삭제된 질문이 되살아날 수 있다. extract.sql을 Athena에서 실행하고 헤더가 있는 CSV를 내려받는다.
2. Python 3.11 이상과 Asia/Seoul 시간대 데이터가 필요하다. 시스템에 시간대 정보가 없으면 tzdata를 설치한다.
   아래 두 번째 인수는 실제 Export의 UTC 스냅샷 시각으로 교체한다.
3. 빈 출력 디렉터리를 사용한다. 모든 검증이 성공한 실행의 results/users/{sub}/latest.json만 게시 대상으로 삼는다.
   생성기는 로컬 파일만 기록한다. 실패한 실행의 산출물은 사용하지 않는다.

```sh
python analytics/build_results.py export.csv 2026-12-17T14:47:13.000Z output
```

사용자별 QA ID로 중복을 제거하고 충돌 시 중단한다. USER# 파티션의 QA# 행만 집계하며
최신 평가를 사용한다. 최근 범위는 스냅샷 당일 포함 KST 7일이다. 도메인별 CONFUSED 비율의
분모는 전체 QA다. 도메인과 정규화한 primaryTag별 최초 질문을 제외한 횟수가 반복 횟수다.
평가 3건 미만은 INSUFFICIENT_DATA, 미분류는 우선순위가 없다.
ZIP의 점수 가중치(헷갈림 60%, 반복 30%, 최근 질문 구성비 10%)를 유지하고 분모가 없는 항목은 제외해 재정규화한다.
점수 50 이상은 HIGH, 25 이상은 MEDIUM, 그 미만은 LOW다.

## 실제 추출 CSV 회귀 검증

검증 입력 SHA-256은 `8421de02ffd0515ab42e51020b58968a2923a90e209b3f6ac6a7301dc3b3328f`다.
원본 CSV는 저장소에 포함하지 않는다. 검증용으로 duckdb 2.0.1을 사용했다.

```sh
python analytics/verify_export.py export.csv
```

- Athena 결과 CSV 28행은 QA 18, FB 4, SESSION 3, MSG 3행이다. ZIP의 snapshotAt과 analyzedAt을 고정해
  다시 생성한 3개 문서가 원본 fixture와 모든 필드에서 일치했다.
- CSV 열을 DynamoDB Export 형태의 중첩 필드로 복원하고 다른 파티션을 추가해 DuckDB에서 extract.sql을 실행했다.
  사용자 행 28개와 활성 QA 18개가 선택됐고 JSON 3개가 다시 일치했다.
  이미 정규화된 열을 사용한 로컬 회귀 검증이며 Glue 스키마와 Athena 엔진을 원격 재검증한 것은 아니다.
- 01은 활성 15건, 전체 3/7(42.86%), SECURITY 2/3(66.67%)이다. 02는 3건으로 평가 부족,
  empty는 0건으로 정상 결과다. AnalyticsFixtureTest는 원본 JSON을 실제 인증 필터와 Mock S3를 거쳐 두 API로 검증한다.

## INT-005 분석 대상 확정

A1 CLI는 원본 fixture 재현용이다. A3 Result는 활성 QA 또는 저장 성공 이력이 확인된 사용자와 S3의 유효한 기존 결과 보유자를 합친다.
피드백 이력과 완료된 단일 저장의 QA ID를 확인한다. 기존 Glue 스키마가 지원할 때만 세션의 마지막 기록 메시지 ID와 일괄 저장 결과의 첫 QA ID도 읽는다.
일반 SESSION, MSG, 선점만 한 IDEM은 제외한다. 지표는 QA만 집계하고 세션 삭제 후에도 남은 QA를 포함한다.
대상자에게 QA가 없으면 build()의 previous_users로 정상 0건을 생성한다. 최초 분석 전 모두 삭제하고 저장 근거도 남지 않은 사용자는 미생성 상태다.
test-analytics-01, test-analytics-02, test-analytics-empty는 정확히 이 ID만 두 입력에서 제외한다.
전체 삭제와 탈퇴는 범위 밖이다. 삭제 이력, 사용자 테이블, dataGeneration을 추가하지 않는다.

콘솔 사전 점검에서 서울 리전 PITR 35일, SSE-S3와 버전 관리 비활성, 비파티션 JSON Glue 테이블,
Athena 엔진 3과 쿼리당 100MB 제한을 확인했다. raw/snapshots/와 athena-output/는 7일 후 만료되므로
이후 동일 배치 복구가 제한된다. results/users/ 및 batch-state/는 자동 만료되지 않는다.
Start, Check, Result Lambda 모두 VPC 미연결로 확정했다. 별도 VPC, Subnet, Security Group 설정은 필요 없다.

## Gate A3 배포 및 검증 현황

2026-12-19 KST 운영 기록 기준으로 공통 ZIP을 Start, Check, Result에 배포했다.
세 함수 모두 `ANALYTICS_PUBLISH=true`로 전환했다. default 그룹에서 일일 분석(03:00 KST)과
복구 점검(2분 간격)을 활성화했다. 로그 보존 기간은 7일이며 분석 경보 6개를 추가했다.

전환 전 `analytics-20261219`는 오전 3시 스냅샷으로 실행해 5분 56초 만에 COMPLETED로 종료했다.
Export 28건 중 분석 대상은 0명이었다. 12월 20~22일 03시 정기 publish는 3회 모두 COMPLETED로 종료했다. 날짜별 2명, 7명, 10명에게 총 19/19건을 게시했다(날짜 간 중복 포함).
QA 추가, 피드백 변경, 단건 삭제, 세션 삭제 후 QA 유지와 일반 메시지 제외를 확인했다.
마지막 QA 삭제 후 22일 배치에서 4건이 정상 0건으로 갱신됐다. [실제 REST 조회 3건](../docs/analytics-api.md#12월-22일-자동-게시-결과-조회) 모두 같은 분석 시각과 analysisAvailable=true를 반환했다.

저장 이력으로 MCP 단건 4건과 웹 기록 저장 6건의 분석 반영을 확인했다. MCP `ask_study`의 실제 저장부터 분석까지의 증빙과 웹 대시보드 브라우저 검증은 남아 있다. [저장 경로 대조](../docs/analytics-pipeline.md#저장-경로-대조) 참조.

22일 Export에는 `WEB_ANSWER#`가 없었다. [Result 입력 호환성 보완](../docs/analytics-pipeline.md#web_answer-입력-호환성)은 정상 마커를 전체 행 수에만 포함한다. 기존 90행과 합성 마커를 추가한 93행 모두에서 게시 결과 10개와 재계산 결과가 일치했다. Python 111건, 혼합 배포 모의 실행 112건이 각각 통과했다. 22일 15:57:05 KST(LastModified)에 Result만 교체했고 AWS와 로컬 ZIP 해시가 일치했다. 실제 마커가 포함된 정기 배치 검증은 남아 있다.

- 검증 모드(`false`)도 Export, 상태 저장, Glue 변경, Athena 및 예약을 실행한다. 사용자별 최종 JSON 쓰기만 차단한다.
- 같은 KST 날짜의 종료 배치는 재사용하지 않는다. 정기 실행과 수동 실행을 같은 날짜에 겹치지 않게 한다.
- Python 3.13에서 운영 문서의 의존성을 설치한 뒤 저장소 루트에서 `python -B -m unittest discover -s analytics`로 AWS 모의 테스트를 실행한다.
- 복구 판단에는 보호된 상태 사본과 `python analytics/inspect_batch.py <상태파일>`을 사용한다.

### Gate B·C 운영 감시 (2026-12-21 KST)

13:31:37에 Check만 교체했다. 세 함수의 CodeSha256이 각각의 로컬 ZIP과 일치했다. Start·Result 코드와 세 함수의 설정·실행 역할을 유지했다.
기존 2분 복구 예약을 재사용해 Lambda와 Scheduler는 추가하지 않았다. 분석 지표 필터는 7개, 경보는 8개로 모두 정상 상태였다.
새 경보 2개가 OK로 전환되면서 SNS 작업이 성공했다. 승인된 이메일 구독 2개, 게시 2건, 전달 성공 4건, 실패 0건을 확인했다. Gmail에서 OK 알림 2건을 수신했다. 실제 장애에 따른 ALARM 전환은 검증하지 않았다.

Check의 2분 복구 점검이 끝나면 당일 상태를 재사용한다. KST 03:10부터 상태 미생성, 04:30부터 미종료를 경고한다. publish 종료 후에는 대상별 처리 기록을 대조하고 매시 첫 2분에 성공 사용자 최대 25명의 실제 결과를 순환 조회한다. 검증 모드는 게시 확인에서 제외한다. 이 감시는 배치를 시작하거나 종료하지 않으며 상태와 사용자 결과를 쓰지 않는다.

배포 후 14:01:22까지 자연 호출 15회가 정상 종료했다. Errors, Throttles, Timeout, monitor_error, 불필요한 복구 예약은 모두 0건이었다.
14:00:26의 `analytics-20261221` 검사에서 `operations_checked`와 `publication_audit`를 확인했다. 게시 성공 7명 전원을 검사했고 missing, stale, invalid, unavailable은 모두 0건이었다.
일반 점검 8회 평균은 263.98ms, 정시 검사 1회는 508.09ms(청구 509ms, 최대 90/256MB)였다. 운영 결과 7개와 fixture 3개, 배치 상태와 해제된 잠금·Lease는 그대로였다.
14:57:45에 Check만 다시 배포했다. 목록 4페이지 안에서 찾은 표본은 검사하고 미확인만 있으면 `audit_incomplete`로 기록한다. 복구 작업 또는 오류가 있으면 `audit_deferred`로 검사를 연기한다. 15:01:56까지 자연 호출 2회가 정상 종료했고 15:00:26에 게시 성공 7명 전원을 확인했다(529.39ms, 이상 0명, unverified 0명).

12월 22일 04~13시 정시 검사 10회에서 정상 0건을 포함해 매회 10명 모두 이상이 없었다. 13:30 기준 공용 default 그룹 호출 유실로 scheduler-errors 경보는 ALARM이었다. 감시 한도와 모의 검증 범위, 실제 청구와 구분한 비용 추정은 운영 문서에 정리했다.

[파이프라인 운영 문서](../docs/analytics-pipeline.md)에서 배포 설정, 검증 결과, 일정과 장애 대응 절차를 확인한다.
