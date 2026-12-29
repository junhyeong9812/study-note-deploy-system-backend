#!/bin/sh
# 학습 DB 를 날마다 04:10(KST)에 떠 /backup 에 둔다 — docker-compose.yml 의 study-db-backup 이 돌린다.
# 접속 값은 libpq 의 환경 변수(PGHOST · PGDATABASE · PGUSER · PGPASSWORD)로만 받는다 — 명령 줄과 로그에 비밀번호가 없다.
# 실패는 표준 오류의 `study-db-backup: FAILED …` 한 줄. 알림은 study-db-backup-watch 가 오래된 백업을 보고 낸다.
set -u
umask 077   # 백업에는 가입한 사람의 답과 이름이 든다 — 주인만 읽는다
. "$(dirname "$0")/study-db-backup-common.sh"

folder=/backup
attempts_per_day=3
retry_seconds=600
dump_limit_seconds=3600   # 답 없는 접속에 매달려 그날의 다음 시도까지 막지 않게

fail() {   # fail <낱말> <까닭 — 첫 줄만>
	rm -f "$temporary"
	echo "study-db-backup: FAILED $1 attempt=$attempts/$attempts_per_day — $(printf '%s' "$2" | head -n 1)" >&2
	return 1
}

# 임시 이름에 뜨고, 끝까지 읽히는 것만 성공한 이름을 얻는다.
# 목록만 보는 `pg_restore --list` 는 뒤가 잘린 파일도 지난다(17 에서 확인) — 내용을 모두 풀어 본다.
back_up() {   # back_up <지금>
	name="study-$(TZ="$kst" date -d "@$1" +%Y%m%d-%H%M%S).dump"
	temporary="$folder/.$name.tmp"
	output="$(timeout "$dump_limit_seconds" pg_dump -Fc --lock-wait-timeout=60000 -f "$temporary" 2>&1)" || { fail dump "$output"; return; }
	[ -s "$temporary" ] || { fail empty "0바이트"; return; }
	output="$(pg_restore -f /dev/null "$temporary" 2>&1)" || { fail unreadable "$output"; return; }
	output="$(mv "$temporary" "$folder/$name" 2>&1)" || { fail rename "$output"; return; }
	echo "study-db-backup: written $name size=$(stat -c %s "$folder/$name")"
	remove_expired "$folder" "$1"
}

run() {
	attempted_due=""
	while true; do
		now="$(date +%s)"
		due="$(TZ="$kst" date -d "$(TZ="$kst" date -d "@$now" +%Y-%m-%d) 04:10:00" +%s)"
		if [ "$due" != "$attempted_due" ]; then attempted_due="$due"; attempts=0; next_attempt=0; fi
		if [ "$now" -ge "$due" ] && [ "$attempts" -lt "$attempts_per_day" ] && [ "$now" -ge "$next_attempt" ]; then
			latest="$(latest_backup "$folder" "$now")"
			if [ -z "$latest" ] || [ "$(backup_epoch "$latest")" -lt "$due" ]; then
				attempts=$((attempts + 1))
				back_up "$now" || next_attempt=$(($(date +%s) + retry_seconds))
			fi
		fi
		sleep 30
	done
}

# 뜨던 중에 강제로 꺼지면(SIGKILL · 정전) 임시 파일이 남는다 — 뜰 때와 끝날 때 치운다
rm -f "$folder"/.study-*.dump.tmp
trap 'rm -f "$folder"/.study-*.dump.tmp; exit 0' TERM INT
# 되풀이는 뒤에서 돌리고 이 셸(PID 1)은 기다린다 — 뜨는 중에도 SIGTERM 에 바로 끝난다
run &
wait $!
exit 1
