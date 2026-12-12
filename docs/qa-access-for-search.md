# QA 접근 규격 (③ → ④ 전달)

> 작성: ③ 저장·피드백 · 대상: ④ 의미 검색 · 기준: 2026-12-12
> 이 문서는 ④가 DynamoDB의 QA를 읽고 쓸 때 지킬 규칙입니다. ⚠️ 표시는 확인이 필요한 항목입니다.
> [PR 22](https://github.com/dwu-ASBG-4th-3team/aws-study-mcp/pull/22)(인덱싱 규칙)와 [PR 30](https://github.com/dwu-ASBG-4th-3team/aws-study-mcp/pull/30)(검색 구현)의 내용을 반영했습니다. 두 PR은 작성 시점에 머지 전입니다.

## 1. 공통: 테이블과 키

| 항목 | 값 |
| --- | --- |
| 테이블 | 환경변수 `DYNAMODB_TABLE_NAME` (단일 테이블) |
| QA 키 | `PK = USER#{userId}`, `SK = QA#{qaId}` |
| 사용자 분리 | 키에 `userId`가 들어가므로 다른 사용자의 `qaId`는 **없는 항목**으로 읽힙니다. |
| 시각 | UTC ISO 8601 문자열, 밀리초 3자리 (`2026-11-24T05:55:00.000Z`) |
| 삭제 | 완전 삭제. 삭제된 QA는 항목이 남지 않습니다. |

## 2. 검색 결과 원문 재조회

검색은 벡터 저장소에서 `qaId`만 가져오고, 원문은 DynamoDB에서 다시 읽습니다 ([search-api.md 7-5](search-api.md#7-처리-흐름)).

| 메서드 | 내용 |
| --- | --- |
| `QaRepository.find(userId, qaId)` | 1건, **강한 일관성**, 없으면 빈 값 |
| `QaRepository.findAll(userId, qaIds)` | 여러 건, `BatchGetItem`, 강한 일관성, 한 번에 최대 100개. PR 30에서 구현 |

사용 규칙
- `findAll`은 **순서를 보장하지 않습니다.** 유사도 순서는 호출하는 쪽에서 맞춥니다.
- 결과에 없는 `qaId`(삭제됐거나 남의 기록)는 검색 결과에서 **버립니다.**
- 응답의 `latestFeedback`, `verification`, `domain`은 벡터 메타데이터가 아니라 **DynamoDB 값**을 씁니다.
- 검색은 읽기만 합니다. QA를 쓰거나 지우지 않습니다.

## 3. 인덱싱 이벤트 (③ 발행)

메시지 형식은 [indexing.md 2장](indexing.md#2-이벤트-메시지-공통)을 따릅니다. `version`과 원문은 싣지 않습니다.

| 시점 | `op` |
| --- | --- |
| 새 QA를 저장한 뒤 (같은 `idempotencyKey` 재요청은 제외) | `UPSERT` |
| 이해도 평가를 저장한 뒤 | `UPDATE_META` |
| QA를 삭제한 뒤 | `DELETE` |

발행에 실패해도 사용자 요청은 성공합니다. 누락된 이벤트는 ④의 재처리와 정합성 점검이 처리합니다.

## 4. 인덱싱 Lambda의 상태 갱신

처리 순서와 충돌 처리의 자세한 내용은 [indexing.md](indexing.md)(PR 22)를 따릅니다. 아래는 ③의 데이터와 맞춰야 하는 규칙입니다.

| 규칙 | 내용 |
| --- | --- |
| 읽기 | `GetItem`, **강한 일관성**. 없으면 벡터 삭제 후 종료 |
| 쓰기 | 항목 전체를 다시 저장하지 않고 **`UpdateItem`으로 임베딩 필드만** 바꿉니다. |
| 조건 | `attribute_exists(PK) AND version = :처음_읽은_version` |
| `version` | **올리지 않습니다.** 사용자의 이해도 평가가 `version` 조건으로 쓰므로, 올리면 평가가 충돌합니다. |
| `updatedAt` | ⚠️ **바꾸지 않습니다.** 사용자에게 보이는 값이고, 저장·평가 시각을 뜻합니다. |
| 평가와의 충돌 | 평가는 `latestFeedback`, `updatedAt`, `version`만 바꾸고 다른 속성은 보존합니다 (테스트로 확인). 평가가 끼어들면 Lambda의 조건부 갱신이 실패하므로 다시 읽어 처리합니다. |
| 상태값 | `embeddingStatus` = `PENDING` → `PROCESSING` → `COMPLETED` / `FAILED` (문자열) |
| 추가 필드 | `embeddingModel`(문자열), `indexedAt`(1장의 시각 형식), `indexedVersion`(숫자), `embeddingAttempts`(숫자), `embeddingError`(오류 코드만, 원문 금지) |
| 예약어 | `version` 등 DynamoDB 예약어는 expression attribute name(`#name`)으로 씁니다. |

추가 필드는 Lambda만 쓰고 읽습니다. 서버의 `QaItem`에는 매핑하지 않았고, 서버의 쓰기는 이 값을 지우지 않습니다.

## 5. 재처리·백필 조회

대상 조건은 [indexing.md 6-3, 8장](indexing.md#6-실패와-재처리)을 따릅니다.

- `Scan` 필터에 `SK begins_with "QA#"`를 넣어 SESSION·MESSAGE를 제외합니다.
- 이벤트의 `userId`, `qaId`는 항목의 같은 이름 속성을 씁니다.
- 새로 저장한 QA에는 `embeddingAttempts`가 **없습니다.** ⚠️ `embeddingAttempts < 5`만 쓰면 속성이 없는 `FAILED` 항목이 빠지므로 `attribute_not_exists(embeddingAttempts) OR embeddingAttempts < 5`로 조회해야 합니다.

## 6. IAM 권한

| 역할 | 필요한 DynamoDB 권한 |
| --- | --- |
| 서버 | 기존 권한에 `dynamodb:BatchGetItem` 추가 (`findAll`) |
| 인덱싱 Lambda | `GetItem`, `UpdateItem` |
| 재처리·백필 | `Scan`, `UpdateItem` |

## 7. 참고

- QA의 질문·답변·도메인·태그는 저장 후 바뀌지 않는다고 가정합니다. 수정 기능이 생기면 `UPSERT`를 다시 발행해야 합니다.
- ERD의 인덱싱 관련 문구(메시지의 `version`, `indexedVersion`)는 PR 22에서 수정합니다.
