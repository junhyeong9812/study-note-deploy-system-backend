#!/bin/sh
# 학습 DB 의 백업이 새것인지 한 시간마다 보고 로그 스트림에 한 줄 넣는다 — docker-compose.yml 의 study-db-backup-watch 가 돌린다.
# 줄의 글자(`study-db-backup: STALE` · `study-db-backup: COPY-STALE`)로 관측 서버가 알린다 — 바꾸면 그 규칙도 바꾼다(README "학습 DB 의 하루 백업").
# 이 줄이 끊기는 것(이 컨테이너가 죽음)은 관측 서버의 무수신 감시가 알린다.
set -u
. "$(dirname "$0")/study-db-backup-common.sh"

folder=/backup
backup_limit_hours=26
copy_limit_hours=50
started="$(date +%s)"

report() {   # report <수준> <글>
	echo "$2"
	reply="$(timeout 5 redis-cli -h redis XADD logs MAXLEN '~' 10000 '*' level "$1" line "-:study-db-backup-watch:$2" 2>&1)"
	case "$reply" in
		[0-9]*-[0-9]*) ;;
		*) echo "study-db-backup-watch: 로그 스트림에 넣지 못했다 — $(printf '%s' "$reply" | head -n 1)" >&2 ;;
	esac
}

check() {
	now="$(date +%s)"

	# 다른 서버의 사본 — 그쪽이 받은 것을 확인할 때마다 last-pulled 가 새로 적힌다.
	# 켰는데 아직 한 번도 없으면 이 감시가 뜬 때부터 잰다. on · off 가 아닌 값은 켠 것으로 본다(잘못 적어 조용히 꺼지지 않게)
	copy_problem=""
	case "${STUDY_DB_BACKUP_COPY:-off}" in
		off) copy=off ;;
		*)
			copy=none; since="$started"
			if [ -e "$folder/last-pulled" ]; then
				pulled=""
				read -r pulled _ < "$folder/last-pulled"
				case "$pulled" in
					''|*[!0-9]*) copy=unreadable; since=0 ;;
					*) copy="$(((now - pulled) / 3600))h"; since="$pulled" ;;
				esac
			fi
			[ $((now - since)) -le $((copy_limit_hours * 3600)) ] || copy_problem="age=$copy limit=${copy_limit_hours}h"
			;;
	esac

	latest="$(latest_backup "$folder" "$now")"
	if [ -z "$latest" ]; then
		report error "study-db-backup: STALE age=none copy=$copy"
	else
		age=$((now - $(backup_epoch "$latest")))
		facts="age=$((age / 3600))h size=$(stat -c %s "$folder/$latest") copy=$copy"
		if [ "$age" -le $((backup_limit_hours * 3600)) ]; then report info "study-db-backup: OK $facts"
		else report error "study-db-backup: STALE $facts limit=${backup_limit_hours}h"; fi
	fi
	[ -z "$copy_problem" ] || report error "study-db-backup: COPY-STALE $copy_problem"
}

trap 'exit 0' TERM INT
while true; do check; sleep 3600; done &
wait $!
exit 1
