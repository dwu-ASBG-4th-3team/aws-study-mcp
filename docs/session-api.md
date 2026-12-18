# 대화 세션 API와 MESSAGE Service

모든 응답은 `BaseResponse<T>`, 성공은 HTTP 200 `COMMON_200`, 시각은 UTC ISO 8601 밀리초 3자리다.

## REST API

| 메서드·경로 | result |
|---|---|
| `GET /api/sessions?limit=&cursor=` | `{ items: [{ sessionId, title, createdAt, updatedAt }], nextCursor }` |
| `POST /api/sessions` (본문 없음) | `{ sessionId, title, createdAt, updatedAt }` |
| `GET /api/sessions/{sessionId}?limit=&cursor=` | 아래 참고 |
| `PATCH /api/sessions/{sessionId}` `{ "title" }` | `{ sessionId, title, updatedAt }` |
| `DELETE /api/sessions/{sessionId}` | `{ sessionId, deleted: true }` |

오류: 400 `COMMON_400`, 401 `COMMON_401`, 404 `SESSION_001`, 409 `COMMON_409`(제목 수정이 계속 충돌할 때), 415 `COMMON_415`, 500 `COMMON_500`.

## 프론트: 상세 조회 변경점

대화 **전체를 주지 않는다.** 커서 페이징으로 바뀌었다.

```json
{
  "sessionId": "...", "title": "...", "createdAt": "...", "updatedAt": "...",
  "hasUnrecordedMessages": true,
  "messages": [ { "messageId": "...", "question": "...", "answer": "...", "referenceCount": 2, "createdAt": "..." } ],
  "nextCursor": null
}
```

- `limit`은 1~50, 기본 20.
- 첫 요청(커서 없음)은 **최신** 메시지 `limit`개다.
- `nextCursor`로 요청하면 **더 오래된** 메시지가 온다. 위로 스크롤할 때 불러와 **목록 앞에 붙인다.**
- 한 페이지 안의 `messages`는 항상 오래된 순이다.
- `nextCursor: null`이면 더 오래된 대화가 없다.
- 세션 정보와 `hasUnrecordedMessages`는 모든 페이지에 같은 기준(최신 메시지)으로 들어 있다.
- 커서는 해당 세션에서만 쓸 수 있다. 세션을 바꾸면 버린다.
- 새 메시지가 추가돼도 이전 페이지는 밀리지 않는다. 새 메시지를 보려면 커서 없이 다시 요청한다.

그 밖에:
- 목록에는 대화 개수가 없다. 목록을 넘기는 중에 수정된 세션은 맨 앞으로 이동하므로, 첫 페이지를 다시 불러와야 보인다.
- 제목은 1~50자이며 이모지는 1자로 센다. (JavaScript에서는 `[...title].length`)
- 삭제가 500이면 같은 요청을 다시 보낸다. 세션은 이미 목록에서 사라졌어도 남은 대화를 마저 지운다.

## 질문 API 담당: `MessageService` 사용법

`com.asbg.awsstudymcp.message.MessageService`를 주입받는다. `userId`는 `CurrentUserProvider`에서만 얻는다.

```java
// 1. 대화 문맥: 최근 5개까지, 오래된 순. 세션 소유권도 여기서 확인된다(없으면 SESSION_001).
List<MessageItem> context = messageService.findRecent(userId, sessionId);

// 2. 의미 검색과 AI 호출 (호출자 구현). 실패하거나 사용자가 중지하면 save를 부르지 않는다.

// 3. 저장
MessageItem saved = messageService.save(userId, sessionId, question, answer, referenceQaIds);
```

반환 타입 `MessageItem` (`findRecent`는 `List<MessageItem>`)

| getter | 타입 | 설명 |
|---|---|---|
| `getMessageId()` | `String` | ULID. 세션 안에서 저장 순서대로 커진다. |
| `getSessionId()` | `String` | 소속 세션 |
| `getUserId()` | `String` | 소유 사용자. 응답에 넣지 않는다. |
| `getQuestion()` | `String` | 앞뒤 공백을 제거해 저장한 질문 |
| `getAnswer()` | `String` | 앞뒤 공백을 제거해 저장한 답변 |
| `getReferenceCount()` | `Integer` | 중복 제거한 참고 QA 수 |
| `getReferenceQaIds()` | `List<String>` | 참고 QA ID. 없으면 빈 목록. 내부 데이터라 응답에 넣지 않는다. |
| `getCreatedAt()` | `Instant` | 논리적 저장 시각(아래 참고). 응답에는 `Timestamps.format(...)`으로 바꿔 넣는다. |

- MESSAGE의 `createdAt`은 실제 시계 값이 아니라 **세션 안에서 순서를 보장하는 논리적 시각**이다. 현재 시각이 세션의 `updatedAt`보다 뒤면 현재 시각(밀리초)이고, 아니면 `updatedAt + 1ms`다. 서버 간 시계 차이가 있으면 호출자의 현재 시각보다 미래일 수 있다. 상세 조회 응답의 `messages[].createdAt`도 같은 값이다.
- `getPk()`, `getSk()`는 DynamoDB 키라서 사용하지 않는다.
- 질문 API 응답을 상세 조회의 메시지와 같은 모양(`messageId`, `question`, `answer`, `referenceCount`, `createdAt`)으로 하려면 `session.dto.res.MessageRes.from(saved)`를 그대로 쓸 수 있다.

`save`
- `question` 2,000자, `answer` 20,000자 이하(앞뒤 공백 제거 후, `String.length()` 기준). 초과하거나 비어 있으면 400이다. **AI 답변이 20,000자를 넘지 않게 출력 길이를 제한해야 한다.**
- 사용자 입력 길이는 AI를 호출하기 전에 질문 API에서도 검사하는 것이 좋다.
- `referenceQaIds`에는 **실제 AI 입력 문맥에 넣은 QA만** 넘긴다. 삭제·`WRONG` QA 제외는 호출자 책임이다. 중복은 Service가 제거한다. `null` 가능.
- 세션 `updatedAt` 갱신과 첫 메시지의 자동 제목까지 한 트랜잭션으로 처리한다.
- AI 호출 중에 세션이 삭제되면 `SESSION_001`이고 아무것도 저장하지 않는다.
- 같은 세션에 저장이 몰려 재시도 10회를 넘기면 409 `COMMON_409`.
- 멱등하지 않다. 같은 요청을 두 번 부르면 두 건이 저장된다.

## 기록 저장 담당: 미저장 대화 조회

```java
MessageService.Unrecorded unrecorded = messageService.findUnrecorded(userId, sessionId);
unrecorded.lastRecordedMessageId(); // 기록한 적 없으면 null. 트랜잭션의 조건 값으로 쓴다.
unrecorded.messages();              // 그 이후 전부, 오래된 순. 비어 있으면 "저장할 새 대화 없음"
```

- `lastRecordedMessageId` 갱신은 이 Service에 없다.
- 갱신할 때 SESSION의 `updatedAt`은 바꾸지 않는다. `updatedAt`은 MESSAGE 저장의 동시성 제어에 쓰이므로, 바꾸게 되면 반드시 이전 값보다 커야 한다.

## 웹 AI 질문 및 기록 저장 연동

아래는 G2 통합 브랜치에서 검증한 요청·응답 초안이다. 경로와 배포 URL은 최종 API 명세에서 확인한다. 요청에는 Cognito 액세스 토큰을 `Authorization: Bearer {accessToken}`으로 전달한다.

| API | HTTP | 요청 본문 | 성공 응답의 `result` |
| --- | --- | --- | --- |
| REST-008 웹 AI 질문 | `POST /api/sessions/{sessionId}/messages` | `{"question":"S3는 뭐야?"}` | `{messageId, question, answer, referenceCount, createdAt}` |
| REST-015 기록으로 저장 | `POST /api/sessions/{sessionId}/records` | `{"idempotencyKey":"<요청별 고유 키>"}` | `{qaIds}` |

성공 응답은 HTTP 200이며 `isSuccess: true`, `code: COMMON_200`과 `result`를 반환한다. 실패 응답에는 `isSuccess: false`, `code`, `message`, `result: null`이 포함된다.

| 조건 | 상태 및 코드 | 웹 처리 |
| --- | --- | --- |
| 질문 누락·공백 또는 기록 저장 키 형식 오류 | 400 `COMMON_400` | 오류 안내 후 입력 유지 |
| 존재하지 않거나 소유권이 없는 세션을 웹 질문에서 조회 | 404 `SESSION_001` | 세션 목록으로 돌아갈 수 있게 안내 |
| 새로 기록할 대화 없음 | 409 `NO_NEW_MESSAGES` | 저장할 새 대화가 없음을 안내 |
| Gemini 호출 제한 | 429 `COMMON_429` | 사용량 제한 안내 |
| 모델 응답 오류 등 | 500 `COMMON_500` | 실패를 표시하고 결과 목록에 추가하지 않음 |

- 웹 질문 응답의 `result`는 세션 상세의 `messages` 항목과 동일한 형식이다. 성공 응답을 받으면 답변을 화면에 표시한다. 답변 대기 중에는 동일 세션에서 추가 질문 제출을 제한한다.
- 기록 저장 버튼의 활성 여부는 세션 상세의 `hasUnrecordedMessages`를 사용한다. 저장 성공 후 세션 상세를 다시 조회해 버튼 상태를 갱신한다. 같은 저장 요청을 재시도할 때는 기존 멱등성 키를 재사용한다.
- 브라우저 중지 신호를 서버 저장 전에 전달하는 방식은 연동 과제다. 브라우저에서 대기를 중지한 후에는 필요 시 세션 상세를 새로 조회해 저장 여부를 확인한다.
- REST-015의 HTTP 응답 형식은 모의 저장 서비스로 검증했다. 실제 복수 QA 트랜잭션과 멱등성은 저장 구현 연결 후 검증한다.
