#!/bin/sh
# 다른 서버가 백업을 당겨 가는 ssh 키의 forced command — 그 키로 할 수 있는 것은 아래 둘뿐이고 나머지는 모두 거절한다.
#   fetch                     가장 새 백업 하나: 첫 줄 `<이름> <크기> <sha256>`, 이어서 내용
#   confirm <이름> <sha256>   받은 것이 여기 있는 것과 같으면 last-pulled 를 지금으로 고친다(study-db-backup-watch 가 본다)
# ~/.ssh/authorized_keys: restrict,command="<이 파일의 절대 경로>" ssh-ed25519 …
# 부른 쪽의 글(SSH_ORIGINAL_COMMAND)은 견주기만 하고 실행하지 않는다.
set -u
umask 077
. "$(dirname "$0")/study-db-backup-common.sh"

folder="${1:-$(dirname "$0")/../data/study-db-backup}"   # 인자는 authorized_keys 를 쓰는 사람만 준다(확인 스크립트가 쓴다)
request="${SSH_ORIGINAL_COMMAND:-}"

stop() { echo "study-db-backup-serve: $1" >&2; exit "$2"; }
digest_of() { sha256sum < "$1" | cut -d ' ' -f 1; }

case "$request" in
	fetch)
		name="$(latest_backup "$folder" "$(date +%s)")"
		[ -n "$name" ] || stop "백업이 없다" 1
		path="$folder/$name"
		size="$(stat -c %s "$path")" && digest="$(digest_of "$path")" && [ "${#digest}" = 64 ] || stop "백업을 읽지 못했다" 1
		printf '%s %s %s\n' "$name" "$size" "$digest" && cat "$path"
		;;
	"confirm "*)
		arguments="${request#confirm }"
		name="${arguments%% *}"
		digest="${arguments#* }"
		backup_epoch "$name" >/dev/null || stop "거절" 64   # 이름 꼴이 아니면 경로로 쓰지 않는다
		path="$folder/$name"
		[ -f "$path" ] && [ ! -L "$path" ] || stop "그 백업이 없다" 1
		[ "$(digest_of "$path")" = "$digest" ] || stop "sha256 이 다르다" 1
		temporary="$folder/.last-pulled.$$.tmp"
		printf '%s %s\n' "$(date +%s)" "$name" > "$temporary" && mv "$temporary" "$folder/last-pulled" || { rm -f "$temporary"; stop "last-pulled 를 적지 못했다" 1; }
		;;
	*) stop "거절" 64 ;;
esac
