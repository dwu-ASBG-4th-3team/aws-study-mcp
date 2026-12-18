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
AWS 서비스 접근에 필요한 IAM 권한은 확인 대기 중이다. 검증 모드에서도 S3 목록 조회와 기존 결과 읽기 권한이 필요하다.
배포 후 파이프라인이 정상 실행되는지 검증하고 결과를 ⑦ 웹·배포 경로 담당자에게 공유한다.

## Gate A3 검증

Python 3.13에서 운영 문서의 의존성을 설치한 뒤 저장소 루트에서 `python -B -m unittest discover -s analytics`를 실행한다.
테스트는 AWS를 모의 호출한다. SQL 재검증에는 원본 Athena CSV와 fixture에서 재구성한 합성 CSV를 구분한다.
세 함수 모두 ANALYTICS_PUBLISH=false로 유지한다. COMPLETED와 mode=validate는 검증 완료이며 게시 건수는 0이다.
AWS에서 Start를 직접 호출하면 이 설정에서도 Export, 상태 저장, Glue 변경, Athena와 일회성 예약이 실행된다.
같은 KST 날짜의 종료 배치는 재사용할 수 없다. 운영 게시와 정기 실행은 보류한다.
Gate A3의 Lambda, Scheduler 예약, 게시 제한과 복구 절차는 [파이프라인 운영 문서](../docs/analytics-pipeline.md)를 참조한다.

기존 Check 함수는 내부 이벤트 `{"eventType":"ANALYTICS_BATCH_RECOVERY_CHECK"}`도 처리한다.
default 그룹의 clfqa-dev-analytics-recovery-check 반복 예약 1개를 2분 간격으로 추가할 예정이다.
일회성 예약과 점검 전달은 최대 3회 재시도, 이벤트 수명 180초를 적용한다.
SCHEDULER_ROLE_ARN은 `arn:aws:iam::202111353453:role/clfqa-dev-analytics-scheduler-role`이다.
배포 전 `python analytics/inspect_batch.py <상태파일>`로 대기 여부와 복구 대상을 확인한다.
점검은 여러 날짜와 Glue 잠금 소유자를 검사한다. 게시 모드를 바꾸지 않으며 AWS 실행은 아직 검증하지 않았다.
