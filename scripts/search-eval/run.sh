#!/usr/bin/env bash
# 의미 검색 평가셋 실행기. AWS CloudShell(ap-northeast-2)에서 테스트 계정으로 실행한다.
#
#   TOKEN=<테스트 계정 Access Token> SUB=<테스트 계정 sub> bash run.sh
#   bash run.sh summarize search-eval-result.json   # 저장된 결과만 다시 요약
#
# 1. eval-set.json의 QA를 서버의 저장 경로와 같게(DynamoDB 저장 + 인덱싱 큐에 UPSERT) 넣고 인덱싱을 기다린다.
#    MCP는 커넥터 OAuth로 받은 토큰(audience = /mcp)만 받으므로 스크립트는 MCP를 쓰지 않는다.
# 2. 바꾼 표현(query)으로 /api/search를 호출해 정답 QA의 순위를 잰다 (도메인 필터 없이 / 있게).
# 3. 같은 검색어를 직접 임베딩해 S3 Vectors에서 유사도를 읽는다. 관계없는 검색어(negatives)의
#    최고 유사도와 비교해 최소 유사도(SEARCH_MIN_SIMILARITY) 후보를 낸다. SKIP_SIM=1이면 건너뛴다.
# 4. 끝나면(중간에 실패해도) 저장한 QA를 REST API로 지운다. 지우지 못한 qaId는 LEFTOVER 파일에 남긴다.
#
# Gemini 키는 Secrets Manager에서 읽어 메모리에만 두고 출력하지 않는다.
set -euo pipefail

API=${API:-https://d2wpgxbf6jk67.cloudfront.net}
DIR=$(cd "$(dirname "$0")" && pwd)
SET=${SET:-$DIR/eval-set.json}
OUT=${OUT:-$PWD/search-eval-result.json}
LEFTOVER=${LEFTOVER:-$PWD/search-eval-leftover.tsv}
VECTOR_BUCKET=${VECTOR_BUCKET:-clf-qa-vectors-dev}
VECTOR_INDEX=${VECTOR_INDEX:-qa-index-gemini-v1}
SECRET_ID=${SECRET_ID:-clfqa/dev/gemini-api-key}
TABLE=${TABLE:-clfqa-dev-qa}
QUEUE=${QUEUE:-clfqa-dev-indexing}
MODEL=${MODEL:-gemini-embedding-2}
DIM=${DIM:-768}
TOP_K=${TOP_K:-5}
WAIT_SECONDS=${WAIT_SECONDS:-120}
# 외부 요청 하나의 최대 시간(초). 응답이 없어도 대기 루프와 정리가 멈추지 않게 한다.
REQUEST_TIMEOUT=${REQUEST_TIMEOUT:-30}

summarize() {
	jq -r '
	def pct(a; b): if b == 0 then "-" else ((a * 1000 / b | round) / 10 | tostring) + "%" end;
	def r3: (. * 1000 | round) / 1000;
	def stats(f): [.[] | f] | {
		n: length,
		top1: (map(select(. == 1)) | length),
		top3: (map(select(. >= 1 and . <= 3)) | length),
		mrr: ((map(if . > 0 then 1 / . else 0 end) | add) / length | r3)
	};
	def row(name; s): "\(name)\t\(s.n)\t\(pct(s.top1; s.n))\t\(pct(s.top3; s.n))\t\(s.mrr)";
	def median: sort | if length == 0 then null else .[(length / 2 | floor)] end;
	.items as $items | (.negatives // []) as $neg | .topK as $k |
	"## 검색 품질 (/api/search, topK \($k))",
	"구분\t건수\tTop-1\tTop-3\tMRR",
	($items | group_by(.domain)[] | row(.[0].domain; stats(.rank))),
	row("전체"; $items | stats(.rank)),
	row("전체(도메인 필터)"; $items | stats(.rankDomain)),
	"",
	"## 실패한 검색어 (정답이 1위가 아님)",
	(($items | map(select(.rank != 1))) as $miss |
		if ($miss | length) == 0 then "없음"
		else ($miss[] | "\(.id)\t순위 \(if .rank == 0 then "없음" else .rank end)\t\(.query)") end),
	"",
	"## 응답시간",
	"중앙값 \(($items | map(.ms) | median) // "-")ms / 최대 \(($items | map(.ms) | max) // "-")ms",
	"",
	"## 유사도 (최소 유사도 기준용)",
	(if (.simMeasured | not) then "유사도 측정 안 함 (SKIP_SIM)"
	else
		($items | map(.sim) | map(select(. != null))) as $pos |
		($neg | group_by(.group) | map({g: .[0].group, max: (map(.maxSim) | map(select(. != null)) | max)})) as $ng |
		($ng | map(.max) | map(select(. != null)) | max) as $nmax |
		($pos | min) as $pmin |
		(if ($pos | length) == 0 then "정답 QA 유사도: 측정됐지만 모두 top\($k) 밖"
		 else "정답 QA 유사도: 최소 \($pmin | r3) / 중앙값 \($pos | median | r3) / 최대 \($pos | max | r3)" end),
		"정답이 top\($k) 밖: \($items | map(select(.sim == null)) | length)건",
		($ng[] | "관계없는 검색어(\(.g)) 최고 유사도: \(.max // "-" | if type == "number" then r3 else . end)"),
		(if $nmax == null then "관계없는 검색어 결과 없음"
		 elif $pmin == null then "정답 유사도가 없어 후보를 낼 수 없음"
		 elif $nmax < $pmin then
			# 설정값은 관계없는 최고 < 후보 <= 정답 최소를 지켜야 한다 (서버는 similarity >= 기준이면 통과).
			((($nmax + $pmin) / 2) as $mid | (($mid * 10000 | round) / 10000) as $rounded |
				(if $nmax < $rounded and $rounded <= $pmin then $rounded else $mid end) as $cand |
				"후보 SEARCH_MIN_SIMILARITY: \($cand) (관계없는 최고 \($nmax)와 정답 최소 \($pmin)의 중간)")
		 else "관계없는 최고(\($nmax | r3)) >= 정답 최소(\($pmin | r3)): 기준 하나로 완전히 나눌 수 없음. 관계없는 최고보다 조금 높게 잡으면 정답 일부가 빠짐"
		 end)
	end)
	' "$1" | column -t -s $'\t'
}

if [ "${1:-}" = "summarize" ]; then
	summarize "${2:-$OUT}"
	exit 0
fi

: "${TOKEN:?TOKEN(테스트 계정 Access Token)이 필요합니다}"
: "${SUB:?SUB(테스트 계정 sub)가 필요합니다}"

WORK=$(mktemp -d)
: > "$WORK/saved.tsv"

new_uuid() {
	cat /proc/sys/kernel/random/uuid 2>/dev/null || uuidgen
}

ulid() {
	python3 -I -c 'import os,time
A="0123456789ABCDEFGHJKMNPQRSTVWXYZ"
n=(int(time.time()*1000)<<80)|int.from_bytes(os.urandom(10),"big")
print("".join(A[(n>>(5*i))&31] for i in range(25,-1,-1)))'
}

# QaService.save와 같은 항목을 만든다 (source = EXTERNAL_AI, version 1, PENDING).
put_qa() {
	local qa=$1 item=$2 now
	now=$(date -u +%Y-%m-%dT%H:%M:%S.%3NZ)
	aws dynamodb put-item --table-name "$TABLE" --condition-expression 'attribute_not_exists(PK)' \
		--cli-read-timeout "$REQUEST_TIMEOUT" --item "$(jq -c --arg qa "$qa" --arg sub "$SUB" --arg now "$now" '{
			PK: {S: "USER#\($sub)"}, SK: {S: "QA#\($qa)"}, qaId: {S: $qa}, userId: {S: $sub},
			question: {S: .question}, answer: {S: .answer}, tags: {L: []}, domain: {S: .domain},
			source: {S: "EXTERNAL_AI"}, verification: {S: "UNVERIFIED"}, referenceCount: {N: "0"},
			embeddingStatus: {S: "PENDING"}, version: {N: "1"}, createdAt: {S: $now}, updatedAt: {S: $now},
			GSI1PK: {S: "USER#\($sub)#DOM#\(.domain)"}, GSI1SK: {S: $now}}' <<< "$item")"
}

publish_upsert() {
	aws sqs send-message --queue-url "$QUEUE_URL" --cli-read-timeout "$REQUEST_TIMEOUT" --output text --query MessageId \
		--message-body "$(jq -nc --arg e "$(new_uuid)" --arg sub "$SUB" --arg qa "$1" --arg at "$(date -u +%Y-%m-%dT%H:%M:%S.%3NZ)" \
			'{schemaVersion: 1, eventId: $e, op: "UPSERT", userId: $sub, qaId: $qa, requestedAt: $at}')" > /dev/null
}

# REST DELETE로 지운다 (서버가 DELETE 이벤트를 발행해 벡터도 지운다). 이미 없으면(QA_001) 지운 것으로 본다.
delete_qa() {
	local i code
	for i in 1 2 3; do
		code=$(curl -sS --max-time "$REQUEST_TIMEOUT" -X DELETE "$API/api/qa/$1" -H "Authorization: Bearer $TOKEN" 2> /dev/null \
			| jq -r 'if .result.deleted == true then "OK" else (.code // "ERR") end' 2> /dev/null || echo ERR)
		[ "$code" = "OK" ] || [ "$code" = "QA_001" ] && return 0
		sleep "$i"
	done
	return 1
}

cleanup() {
	local id qa deleted=0 failed=0
	: > "$WORK/failed.tsv"
	while IFS=$'\t' read -r id qa; do
		[ -n "$qa" ] || continue
		if delete_qa "$qa"; then
			deleted=$((deleted + 1))
		else
			failed=$((failed + 1))
			printf '%s\t%s\n' "$id" "$qa" >> "$WORK/failed.tsv"
		fi
	done < "$WORK/saved.tsv"
	echo "테스트 QA ${deleted}건 삭제" >&2
	if [ "$failed" -gt 0 ]; then
		cp "$WORK/failed.tsv" "$LEFTOVER"
		echo "⚠️ 삭제 실패 ${failed}건 → $LEFTOVER" >&2
		echo "   테스트 계정을 지우기 전에 이 QA들을 정리하세요." >&2
		rm -rf "$WORK"
		exit 2
	else
		rm -f "$LEFTOVER"
		echo "정리 완료: 남은 테스트 QA 없음 (이제 테스트 계정을 지워도 됨)" >&2
	fi
	rm -rf "$WORK"
}
trap cleanup EXIT

status() {
	curl -sS --max-time "$REQUEST_TIMEOUT" "$API/api/qa/$1" -H "Authorization: Bearer $TOKEN" 2> /dev/null \
		| jq -r '.result.embeddingStatus // "NONE"' 2> /dev/null || echo "UNKNOWN"
}

# 검색 결과에서 정답 순위(없으면 0)와 응답시간(ms)을 낸다.
search_rank() {
	local body resp
	body=$(jq -nc --arg q "$1" --arg d "$3" --argjson k "$TOP_K" '{query:$q,topK:$k} + (if $d == "" then {} else {domain:$d} end)')
	resp=$(curl -sS --max-time "$REQUEST_TIMEOUT" -X POST "$API/api/search" -H "Authorization: Bearer $TOKEN" \
		-H 'Content-Type: application/json' -d "$body" -w '\n%{time_total}')
	printf '%s' "${resp%$'\n'*}" | jq -r --arg id "$2" \
		'if .isSuccess then ([.result.results[].qaId] | (index($id) // -1) + 1) else error("검색 실패: \(.code)") end'
	awk -v t="${resp##*$'\n'}" 'BEGIN{printf "%d\n", t * 1000}'
}

QUEUE_URL=$(aws sqs get-queue-url --queue-name "$QUEUE" --query QueueUrl --output text)
echo "1/4 QA $(jq '.items | length' "$SET")건 저장" >&2
while read -r item; do
	id=$(jq -r .id <<< "$item")
	qa=$(ulid)
	# 저장 응답을 못 받아도 지울 수 있게 먼저 기록한다. 없는 QA는 삭제에서 QA_001로 끝난다.
	printf '%s\t%s\n' "$id" "$qa" >> "$WORK/saved.tsv"
	put_qa "$qa" "$item" || { echo "저장 실패: $id" >&2; exit 1; }
	publish_upsert "$qa" || { echo "인덱싱 이벤트 발행 실패: $id" >&2; exit 1; }
done < <(jq -c '.items[]' "$SET")

echo "2/4 인덱싱 완료 대기 (최대 ${WAIT_SECONDS}초)" >&2
deadline=$((SECONDS + WAIT_SECONDS))
while :; do
	pending=0
	while IFS=$'\t' read -r _ qa; do
		[ "$(status "$qa")" = "COMPLETED" ] || pending=$((pending + 1))
		[ "$SECONDS" -lt "$deadline" ] || break
	done < "$WORK/saved.tsv"
	[ "$pending" -eq 0 ] && break
	if [ "$SECONDS" -ge "$deadline" ]; then
		echo "인덱싱이 ${WAIT_SECONDS}초 안에 끝나지 않음" >&2
		exit 1
	fi
	echo "  남은 ${pending}건" >&2
	sleep 5
done

echo "3/4 /api/search 순위 측정" >&2
: > "$WORK/items.jsonl"
while IFS=$'\t' read -r id qa; do
	item=$(jq -c --arg id "$id" '.items[] | select(.id == $id)' "$SET")
	query=$(jq -r .query <<< "$item")
	domain=$(jq -r .domain <<< "$item")
	{ read -r rank; read -r ms; } < <(search_rank "$query" "$qa" "")
	{ read -r rank_domain; read -r _; } < <(search_rank "$query" "$qa" "$domain")
	jq -c --arg qa "$qa" --argjson r "$rank" --argjson rd "$rank_domain" --argjson ms "$ms" \
		'{id, domain, query, qaId: $qa, rank: $r, rankDomain: $rd, ms: $ms, sim: null}' <<< "$item" >> "$WORK/items.jsonl"
done < "$WORK/saved.tsv"

: > "$WORK/neg.jsonl"
sim_measured=false
if [ "${SKIP_SIM:-0}" != "1" ]; then
	echo "4/4 유사도 측정 (Gemini 직접 임베딩 + S3 Vectors)" >&2
	KEY=$(aws secretsmanager get-secret-value --secret-id "$SECRET_ID" --query SecretString --output text)
	# 서버의 GeminiEmbeddingProvider.embedQuery와 같은 접두어·차원으로 임베딩한다.
	sims() {
		local vec
		vec=$(curl -sS --max-time "$REQUEST_TIMEOUT" "https://generativelanguage.googleapis.com/v1beta/models/$MODEL:embedContent" \
			-H "x-goog-api-key: $KEY" -H 'Content-Type: application/json' \
			-d "$(jq -nc --arg t "task: search result | query: $1" --argjson d "$DIM" '{content:{parts:[{text:$t}]},outputDimensionality:$d}')" \
			| jq -c '{float32: .embedding.values}')
		aws s3vectors query-vectors --cli-read-timeout "$REQUEST_TIMEOUT" --vector-bucket-name "$VECTOR_BUCKET" \
			--index-name "$VECTOR_INDEX" --query-vector "$vec" --top-k "$TOP_K" \
			--filter "$(jq -nc --arg s "$SUB" '{userId: {"$eq": $s}}')" \
			--return-distance --output json | jq -c '[.vectors[] | {key, sim: (1 - .distance)}]'
	}
	while read -r row; do
		hits=$(sims "$(jq -r .query <<< "$row")")
		jq -c --argjson h "$hits" '. as $r | .sim = ([$h[] | select(.key == $r.qaId) | .sim] | first)' <<< "$row"
	done < "$WORK/items.jsonl" > "$WORK/items2.jsonl"
	mv "$WORK/items2.jsonl" "$WORK/items.jsonl"
	jq -c '.negatives[]' "$SET" | while read -r neg; do
		hits=$(sims "$(jq -r .query <<< "$neg")")
		jq -c --argjson h "$hits" '. + {maxSim: ([$h[].sim] | max)}' <<< "$neg"
	done > "$WORK/neg.jsonl"
	unset KEY
	sim_measured=true
fi

jq -n --slurpfile items "$WORK/items.jsonl" --slurpfile neg "$WORK/neg.jsonl" \
	--arg at "$(date -u +%FT%TZ)" --arg api "$API" --argjson k "$TOP_K" --argjson sm "$sim_measured" \
	'{measuredAt: $at, api: $api, topK: $k, simMeasured: $sm, items: $items, negatives: $neg}' > "$OUT"
echo "결과 저장: $OUT" >&2
summarize "$OUT"
