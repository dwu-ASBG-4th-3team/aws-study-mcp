# 의미 검색 평가셋

CLF 4개 도메인(CONCEPTS, SECURITY, TECH, BILLING) × 5개 QA로 배포 환경의 의미 검색 품질을 잰다.

| 파일 | 내용 |
| --- | --- |
| `eval-set.json` | 저장할 QA 20개와 표현을 바꾼 검색어, 관계없는 검색어 8개 |
| `run.sh` | 저장 → 인덱싱 대기 → `/api/search` 순위 측정 → 유사도 측정 → 정리 |

QA는 서버 저장 경로(`QaService.save`)와 같은 항목을 DynamoDB에 넣고 인덱싱 큐에 `UPSERT`를 보내 저장한다. MCP(`save_qa`)는 커넥터 OAuth 로그인으로 받은 토큰(audience에 `/mcp` 리소스 URL 포함)만 받아서, 스크립트의 일반 로그인 토큰으로는 401이 난다. 인덱싱 Lambda, `/api/search`, `DELETE /api/qa/{qaId}`는 실제 서비스 경로 그대로 쓴다.

## 측정 항목

- **Top-1 / Top-3 / MRR**: 바꾼 표현으로 검색했을 때 정답 QA의 순위. 도메인 필터 없이, 있게 두 번 잰다.
- **응답시간**: `/api/search` 왕복 시간(ms).
- **유사도**: 검색어를 서버와 같은 방식(`task: search result | query: ` 접두어, 768차원)으로 임베딩해 S3 Vectors에서 읽는다.
  정답 QA의 최소 유사도와 관계없는 검색어의 최고 유사도를 비교해 `SEARCH_MIN_SIMILARITY` 후보를 낸다.

## 실행 (AWS CloudShell, ap-northeast-2)

필요 권한: Cognito 테스트 계정 생성·삭제, `dynamodb:PutItem`(`clfqa-dev-qa`), `sqs:GetQueueUrl`·`sqs:SendMessage`(`clfqa-dev-indexing`), `secretsmanager:GetSecretValue`(`clfqa/dev/gemini-api-key`), `s3vectors:QueryVectors`와 `s3vectors:GetVectors`(`userId` 필터로 조회할 때 필요).
Gemini 키는 메모리에만 두고 출력하지 않는다.

```bash
mkdir -p ~/search-eval && cd ~/search-eval && for f in eval-set.json run.sh; do curl -sSfO https://raw.githubusercontent.com/dwu-ASBG-4th-3team/aws-study-mcp/dev/scripts/search-eval/$f; done
```

실행마다 새 테스트 계정을 만들고 토큰과 `sub`를 받는다. 비밀번호는 화면에 표시되지 않는다.
이름이 겹치는 기존 계정을 건드리지 않도록 계정 생성이 성공했을 때만 다음 명령을 실행한다. `export X=$(...)`는 안의 명령이 실패해도 성공으로 끝나므로, 값을 먼저 받은 뒤 export한다.

```bash
POOL=ap-northeast-2_7ivw5PWWi; CID=hct0gqruv75sfqkmv09shqfj0; U=search-eval-$(date +%s)@example.com; read -s -p "테스트 비밀번호: " PW; echo
aws cognito-idp admin-create-user --user-pool-id $POOL --username $U --user-attributes Name=email,Value=$U Name=email_verified,Value=true --message-action SUPPRESS > /dev/null \
  && aws cognito-idp admin-set-user-password --user-pool-id $POOL --username $U --password "$PW" --permanent \
  && T=$(aws cognito-idp initiate-auth --client-id $CID --auth-flow USER_AUTH --auth-parameters "USERNAME=$U,PREFERRED_CHALLENGE=PASSWORD,PASSWORD=$PW" --query AuthenticationResult.AccessToken --output text) \
  && S=$(aws cognito-idp admin-get-user --user-pool-id $POOL --username $U --query "UserAttributes[?Name=='sub'].Value" --output text) \
  && export TOKEN=$T SUB=$S && echo "준비 완료: $U"
```

```bash
bash run.sh
```

끝나면(중간에 실패해도) 저장한 QA를 지운다. 마지막에 **"정리 완료: 남은 테스트 QA 없음"**이 나왔을 때만 테스트 계정을 지운다.
삭제에 실패한 QA가 있으면 `search-eval-leftover.tsv`에 qaId를 남긴다. 이때는 계정을 지우기 전에 같은 토큰으로 `DELETE /api/qa/{qaId}`를 다시 호출해 정리한다.

```bash
aws cognito-idp admin-delete-user --user-pool-id $POOL --username $U; unset PW TOKEN
```

결과 JSON은 `search-eval-result.json`에 남고, `bash run.sh summarize search-eval-result.json`으로 다시 요약할 수 있다.
유사도 측정을 빼려면 `SKIP_SIM=1 bash run.sh`.
