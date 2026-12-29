#!/bin/sh
# 다른 서버에서 가장 새 학습 DB 백업을 당겨 온다 — 하루 한 번 crontab 으로 돌린다.
#   study-db-backup-pull.sh <ssh 목적지 user@host> <전용 개인 키> <받는 폴더>
# 받은 것의 크기와 sha256 이 맞을 때만 이름을 주고, 그 뒤에 보낸 쪽에 확인을 알린다(그쪽의 last-pulled).
# 도중에 끊기거나 값이 틀리면 표준 오류에 한 줄을 남기고 1 로 끝난다 — 성공으로 적히는 것이 없으므로 이틀 뒤 COPY-STALE 알림이 온다.
# 같은 폴더의 study-db-backup-common.sh 를 함께 둔다.
set -u
umask 077
. "$(dirname "$0")/study-db-backup-common.sh"

[ $# = 3 ] || { echo "쓰는 법: $0 <user@host> <개인 키> <받는 폴더>" >&2; exit 64; }
source_host="$1"; key="$2"; folder="$3"
now="$(date +%s)"

fail() { echo "$(TZ="$kst" date -d "@$now" '+%F %T') study-db-backup-pull: FAILED $1" >&2; exit 1; }
ask() {   # ask <보낼 말>
	ssh -T -i "$key" -o IdentitiesOnly=yes -o BatchMode=yes -o ConnectTimeout=15 -o ServerAliveInterval=15 -o ServerAliveCountMax=4 -- "$source_host" "$1"
}

mkdir -p "$folder" || fail "받는 폴더를 만들지 못했다"
find "$folder" -maxdepth 1 -type f -name '.study-pull.*.tmp' -mtime +0 -exec rm -f {} +   # 강제로 꺼진 앞 실행이 남긴 것(하루 넘은 것만 — 겹친 실행의 것은 두고)
received="$folder/.study-pull.$$.received.tmp"
temporary="$folder/.study-pull.$$.dump.tmp"
trap 'rm -f "$received" "$temporary"' EXIT
trap 'exit 1' HUP INT TERM

ask fetch > "$received" || fail "받다가 끊겼거나 거절됐다"
read -r name size digest < "$received" || fail "첫 줄이 없다"
epoch="$(backup_epoch "$name")" || fail "이름의 꼴이 틀렸다"
[ "$epoch" -le $((now + 3600)) ] || fail "앞날의 이름이다: $name"
tail -n +2 "$received" > "$temporary" || fail "내용을 쓰지 못했다"
[ "$(stat -c %s "$temporary")" = "$size" ] || fail "크기가 다르다: $name"
[ "$(sha256sum < "$temporary" | cut -d ' ' -f 1)" = "$digest" ] || fail "sha256 이 다르다: $name"
sync "$temporary" && mv "$temporary" "$folder/$name" || fail "이름을 바꾸지 못했다: $name"
remove_expired "$folder" "$epoch"
ask "confirm $name $digest" || fail "받았지만 보낸 쪽에 확인을 알리지 못했다: $name"
echo "$(TZ="$kst" date -d "@$now" '+%F %T') study-db-backup-pull: pulled $name size=$size"
