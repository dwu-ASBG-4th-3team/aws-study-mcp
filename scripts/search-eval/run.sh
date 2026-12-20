#!/usr/bin/env bash
# 의미 검색 평가셋 실행기. AWS CloudShell(ap-northeast-2)에서 테스트 계정으로 실행한다.
#
#   TOKEN=<테스트 계정 Access Token> SUB=<테스트 계정 sub> bash run.sh
#   bash run.sh summarize search-eval-result.json   # 저장된 결과만 다시 요약
#
# 1. eval-set.json의 QA를 MCP save_qa로 저장하고 인덱싱이 끝날 때까지 기다린다.
# 2. 바꾼 표현(query)으로 /api/search를 호출해 정답 QA의 순위를 잰다 (도메인 필터 없이 / 있게).
# 3. 같은 검색어를 직접 임베딩해 S3 Vectors에서 유사도를 읽는다. 관계없는 검색어(negatives)의
#    최고 유사도와 비교해 최소 유사도(SEARCH_MIN_SIMILARITY) 후보를 낸다. SKIP_SIM=1이면 건너뛴다.
# 4. 끝나면(중간에 실패해도) 저장한 QA를 지운다.
#
# Gemini 키는 Secrets Manager에서 읽어 메모리에만 두고 출력하지 않는다.
set -euo pipefail

API=${API:-https://d2wpgxbf6jk67.cloudfront.net}
DIR=$(cd "$(dirname "$0")" && pwd)
SET=${SET:-$DIR/eval-set.json}
OUT=${OUT:-$PWD/search-eval-result.json}
VECTOR_BUCKET=${VECTOR_BUCKET:-clf-qa-vectors-dev}
VECTOR_INDEX=${VECTOR_INDEX:-qa-index-gemini-v1}
SECRET_ID=${SECRET_ID:-clfqa/dev/gemini-api-key}
MODEL=${MODEL:-gemini-embedding-2}
DIM=${DIM:-768}
TOP_K=${TOP_K:-5}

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
	.items as $items | (.negatives // []) as $neg |
	"## 검색 품질 (/api/search, topK \(.topK))",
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
	(($items | map(.sim) | map(select(. != null))) as $pos |
		($neg | group_by(.group) | map({g: .[0].group, max: (map(.maxSim) | map(select(. != null)) | max)})) as $ng |
		if ($pos | length) == 0 then "유사도 측정 안 함 (SKIP_SIM)"
		else
			"정답 QA 유사도: 최소 \($pos | min | r3) / 중앙값 \($pos | median | r3) / 최대 \($pos | max | r3)",
			"정답이 top\(.topK) 밖: \($items | map(select(.sim == null)) | length)건",
			($ng[] | "관계없는 검색어(\(.g)) 최고 유사도: \(.max // "-" | if type == "number" then r3 else . end)"),
			(($ng | map(.max) | map(select(. != null)) | max) as $nmax | ($pos | min) as $pmin |
				if $nmax == null then "관계없는 검색어 결과 없음"
				elif $nmax < $pmin then "후보 SEARCH_MIN_SIMILARITY: \((($nmax + $pmin) / 2) | r3) (관계없는 최고와 정답 최소의 중간)"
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

mcp() {
	curl -sS -X POST "$API/mcp" -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
		-H 'Accept: application/json, text/event-stream' -H 'MCP-Protocol-Version: 2025-06-18' \
		-d "$(jq -nc --arg n "$1" --argjson a "$2" '{jsonrpc:"2.0",id:1,method:"tools/call",params:{name:$n,arguments:$a}}')" \
		| sed 's/^data: //' | grep '^{' | jq -r '.result.content[0].text'
}

cleanup() {
	local id qa
	while IFS=$'\t' read -r id qa; do
		[ -n "$qa" ] && mcp delete_qa "$(jq -nc --arg q "$qa" '{qaId:$q}')" > /dev/null || true
	done < "$WORK/saved.tsv"
	echo "테스트 QA $(wc -l < "$WORK/saved.tsv" | tr -d ' ')건 삭제" >&2
	rm -rf "$WORK"
}
trap cleanup EXIT

status() {
	curl -sS "$API/api/qa/$1" -H "Authorization: Bearer $TOKEN" | jq -r '.result.embeddingStatus // "NONE"'
}

# 검색 결과에서 정답 순위(없으면 0)와 응답시간(ms)을 낸다.
search_rank() {
	local body resp
	body=$(jq -nc --arg q "$1" --arg d "$3" --argjson k "$TOP_K" '{query:$q,topK:$k} + (if $d == "" then {} else {domain:$d} end)')
	resp=$(curl -sS -X POST "$API/api/search" -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
		-d "$body" -w '\n%{time_total}')
	printf '%s' "${resp%$'\n'*}" | jq -r --arg id "$2" \
		'if .isSuccess then ([.result.results[].qaId] | (index($id) // -1) + 1) else error("검색 실패: \(.code)") end'
	awk -v t="${resp##*$'\n'}" 'BEGIN{printf "%d\n", t * 1000}'
}

echo "1/4 QA $(jq '.items | length' "$SET")건 저장" >&2
jq -c '.items[]' "$SET" | while read -r item; do
	args=$(jq -c --arg k "$(cat /proc/sys/kernel/random/uuid 2>/dev/null || uuidgen)" '{question, answer, domain, idempotencyKey: $k}' <<< "$item")
	qa=$(mcp save_qa "$args" | jq -r '.qaId // empty' || true)
	[ -n "$qa" ] || { echo "저장 실패: $(jq -r .id <<< "$item")" >&2; exit 1; }
	printf '%s\t%s\n' "$(jq -r .id <<< "$item")" "$qa" >> "$WORK/saved.tsv"
done

echo "2/4 인덱싱 완료 대기" >&2
for _ in $(seq 24); do
	pending=0
	while IFS=$'\t' read -r _ qa; do
		[ "$(status "$qa")" = "COMPLETED" ] || pending=$((pending + 1))
	done < "$WORK/saved.tsv"
	[ "$pending" -eq 0 ] && break
	echo "  남은 ${pending}건" >&2
	sleep 5
done
[ "$pending" -eq 0 ] || { echo "인덱싱이 2분 안에 끝나지 않음" >&2; exit 1; }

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
if [ "${SKIP_SIM:-0}" != "1" ]; then
	echo "4/4 유사도 측정 (Gemini 직접 임베딩 + S3 Vectors)" >&2
	KEY=$(aws secretsmanager get-secret-value --secret-id "$SECRET_ID" --query SecretString --output text)
	# 서버의 GeminiEmbeddingProvider.embedQuery와 같은 접두어·차원으로 임베딩한다.
	sims() {
		local vec
		vec=$(curl -sS "https://generativelanguage.googleapis.com/v1beta/models/$MODEL:embedContent" \
			-H "x-goog-api-key: $KEY" -H 'Content-Type: application/json' \
			-d "$(jq -nc --arg t "task: search result | query: $1" --argjson d "$DIM" '{content:{parts:[{text:$t}]},outputDimensionality:$d}')" \
			| jq -c '{float32: .embedding.values}')
		aws s3vectors query-vectors --vector-bucket-name "$VECTOR_BUCKET" --index-name "$VECTOR_INDEX" \
			--query-vector "$vec" --top-k "$TOP_K" --filter "$(jq -nc --arg s "$SUB" '{userId: {"$eq": $s}}')" \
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
fi

jq -n --slurpfile items "$WORK/items.jsonl" --slurpfile neg "$WORK/neg.jsonl" \
	--arg at "$(date -u +%FT%TZ)" --arg api "$API" --argjson k "$TOP_K" \
	'{measuredAt: $at, api: $api, topK: $k, items: $items, negatives: $neg}' > "$OUT"
echo "결과 저장: $OUT" >&2
summarize "$OUT"
