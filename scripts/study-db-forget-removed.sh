#!/usr/bin/env bash
# 되살린 DB(study_restored)에서, 백업 뒤에 탈퇴 · 삭제됐거나 기록을 지운 사람을 다시 지운다 — 이름을 맞바꾸기 전에 돌린다(README "되살리는 차례").
#   scripts/study-db-forget-removed.sh current                      # 지금 DB 에 없는 계정과 방문자를 찾는다
#   scripts/study-db-forget-removed.sh ids <계정 번호들> <방문자 번호들>   # 지금 DB 를 읽을 수 없을 때, 로그에서 찾은 번호(쉼표 목록 · 없으면 -)
# 몇 개 가운데 몇 개를 지우는지 보이고, 그 수를 그대로 쳐야 한 트랜잭션으로 지운다. 지금 DB 는 읽기만 한다.
# 지금 DB 를 읽지 못했거나 읽은 것이 비었으면 멈춘다 — 그대로 견주면 멀쩡한 사람이 모두 "지금 없음"이 된다.
set -euo pipefail
export LC_ALL=C   # sort 와 comm 의 차례를 같게
container="${STUDY_DB_CONTAINER:-backend-postgres}"   # 확인 스크립트만 바꾼다

stop() { echo "study-db-forget-removed: 멈춤 — $1. 아무것도 지우지 않았다" >&2; exit 1; }
query() {   # query <current|restored> — SQL 은 표준 입력으로
	docker exec -i "$container" sh -c 'case "$1" in current) name="$POSTGRES_DB" ;; *) name=study_restored ;; esac
		exec psql -U "$POSTGRES_USER" -d "$name" -qAtX -F " " -v ON_ERROR_STOP=1' query "$1"
}
ids_of() {   # ids_of <current|restored> <표> → 정렬한 번호. psql 의 성공을 본 뒤에 정렬한다
	local ids
	ids="$(query "$1" <<<"SELECT id FROM $2")" || return 1
	[ -n "$ids" ] || { echo "$2 가 비었다($1)" >&2; return 1; }
	sort <<<"$ids"
}
missing() {   # missing <표> → 되살린 DB 에는 있고 지금 DB 에는 없는 번호(쉼표 목록)
	local current restored
	current="$(ids_of current "$1")" || return 1
	restored="$(ids_of restored "$1")" || return 1
	comm -13 <(printf '%s\n' "$current") <(printf '%s\n' "$restored") | paste -sd, -
}

case "${1:-}:$#" in
	current:1)
		accounts="$(missing account)" || stop "지금 DB 나 되살린 DB 의 계정을 읽지 못했거나 비었다"
		visitors="$(missing study_visitor)" || stop "지금 DB 나 되살린 DB 의 방문자를 읽지 못했거나 비었다"
		;;
	ids:3)
		accounts="${2/#-/}"; visitors="${3/#-/}"
		for list in "$accounts" "$visitors"; do
			[[ "$list" =~ ^([0-9]+(,[0-9]+)*)?$ ]] || stop "번호의 목록이 아니다: $list"
		done
		;;
	*) sed -n '2,6p' "$0" >&2; exit 64 ;;
esac

account_rows="id = ANY('{$accounts}'::bigint[])"
visitor_rows="id = ANY('{$visitors}'::bigint[]) OR account_id = ANY('{$accounts}'::bigint[])"
counted="$(query restored <<SQL
SELECT (SELECT count(*) FROM account WHERE $account_rows), (SELECT count(*) FROM account),
       (SELECT count(*) FROM study_visitor WHERE $visitor_rows), (SELECT count(*) FROM study_visitor),
       (SELECT count(*) FROM quiz_attempt WHERE visitor_id IN (SELECT id FROM study_visitor WHERE $visitor_rows))
SQL
)" || stop "되살린 DB 를 세지 못했다"
read -r account_count account_total visitor_count visitor_total attempt_count <<<"$counted"

echo "되살린 DB 에서 다시 지울 것(백업 뒤에 지워진 사람)"
echo "  계정    $account_total 가운데 $account_count : ${accounts:--}"
echo "  방문자  $visitor_total 가운데 $visitor_count : ${visitors:--}"
echo "  딸린 답 $attempt_count · 모든 로그인 세션(모두 다시 로그인한다)"
echo "뜻밖에 많으면 지금 DB 가 상한 것이다 — 그만둔다."
printf '지우려면 두 수를 그대로 친다(%s %s): ' "$account_count" "$visitor_count"
read -r answer || answer=""
echo
[ "$answer" = "$account_count $visitor_count" ] || stop "확인하지 않았다"

query restored <<SQL || stop "지우다 실패해 되돌렸다"
BEGIN;
DELETE FROM study_visitor WHERE $visitor_rows;
DELETE FROM account WHERE $account_rows;
DELETE FROM account_session;
COMMIT;
SQL
echo "study-db-forget-removed: 다시 지웠다 — 계정 $account_count · 방문자 $visitor_count"
