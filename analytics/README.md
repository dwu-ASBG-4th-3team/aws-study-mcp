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

## INT-005의 남은 결정

DynamoDbQaRepository.delete는 deleteItem을 호출한다. empty의 SESSION과 MSG가 남아 있어 0건 결과를 만들 수 있지만
마지막 파티션 행까지 사라지면 Export만으로 이전 결과의 소유자를 찾을 수 없다. 빈 입력으로 이를 재현했다.
생성기는 선택 인수 `--previous-users eligible.txt`로 대상 sub를 한 줄씩 받을 수 있으며 대상이 주어지면
0건 결과를 생성하는 것까지 검증했다. 이 명단은 전체 삭제·탈퇴 대상이 제외된 경우에만 사용한다.
기존 S3 키 전체를 자동 재사용하지 않는다. 사용자 명단 공급원, 전체 삭제와 dataGeneration 정책은
INT-005 담당자와 확정해야 한다. Lambda, Scheduler 및 AWS 쓰기는 포함하지 않는다.
