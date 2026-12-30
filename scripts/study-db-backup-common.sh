# 학습 DB 백업의 파일 이름과 보관 — 뜨는 쪽 · 살피는 쪽 · 내는 쪽 · 당기는 쪽이 함께 읽는다(`. study-db-backup-common.sh`).
# busybox 의 sh(컨테이너)와 dash · GNU 도구(서버)에서 모두 돈다.
# 이름 = study-<YYYYMMDD-HHMMSS>.dump, 뜨기 시작한 한국 시각. 파일의 때는 언제나 이름으로 본다(복사하면 수정 시각이 바뀐다).

kst="KST-9"   # 두 이미지에 시간대 자료(Asia/Seoul)가 없어 글자로 적는다
keep_seconds=$((14 * 24 * 3600))

# backup_epoch <이름> → 뜬 때(epoch 초). 자기 이름 꼴이 아니면 실패
backup_epoch() {
	case "$1" in
		study-[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]-[0-9][0-9][0-9][0-9][0-9][0-9].dump) ;;
		*) return 1 ;;
	esac
	TZ="$kst" date -d "$(printf '%s' "$1" | sed -E 's/^study-(....)(..)(..)-(..)(..)(..)\.dump$/\1-\2-\3 \4:\5:\6/')" +%s 2>/dev/null
}

# latest_backup <폴더> <지금> → 가장 새 백업의 이름. 앞날의 이름은 보지 않는다(시계가 앞섰던 흔적이 오래된 것을 가리지 않게). 없으면 빈 글
latest_backup() {
	latest=""
	for path in "$1"/study-*.dump; do   # 이름의 차례 = 시각의 차례
		[ -f "$path" ] && [ ! -L "$path" ] || continue
		epoch="$(backup_epoch "${path##*/}")" || continue
		[ "$epoch" -le "$2" ] && latest="${path##*/}"
	done
	printf '%s' "$latest"
}

# remove_expired <폴더> <새 백업의 때> — 새 백업보다 14일 넘게 앞선 자기 이름 꼴의 파일만 지운다. 새 백업을 얻은 때에만 부른다.
# "지금"이 아니라 새 백업의 때에서 재므로, 뜨기가 오래 멈춘 동안 같은 파일을 다시 당겨도 남은 것을 지우지 않는다.
remove_expired() {
	for path in "$1"/study-*.dump; do
		[ -f "$path" ] && [ ! -L "$path" ] || continue
		epoch="$(backup_epoch "${path##*/}")" || continue
		[ $(($2 - epoch)) -gt "$keep_seconds" ] || continue
		rm -f "$path" || echo "study-db-backup: FAILED cleanup ${path##*/} — 14일 지난 백업을 지우지 못했다" >&2
	done
}
