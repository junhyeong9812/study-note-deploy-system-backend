#!/usr/bin/env bash
# 학습 DB 의 백업을 임시 postgres 에 되살려 표마다 줄 수를 찍는다 — 운영 DB 에는 닿지 않는다(네트워크 없는 컨테이너 하나, 끝나면 그것만 지운다).
#   scripts/study-db-backup-drill.sh [백업 파일]     # 없으면 data/study-db-backup 의 가장 새 것
set -euo pipefail
script_folder="$(cd "$(dirname "$0")" && pwd)"
. "$script_folder/study-db-backup-common.sh"

file="${1:-}"
if [ -z "$file" ]; then
	folder="$script_folder/../data/study-db-backup"
	latest="$(latest_backup "$folder" "$(date +%s)")"
	[ -n "$latest" ] || { echo "study-db-backup-drill: $folder 에 백업이 없다" >&2; exit 1; }
	file="$folder/$latest"
fi
[ -r "$file" ] || { echo "study-db-backup-drill: 읽을 수 없다: $file" >&2; exit 1; }

container="study-db-backup-drill-$$-$(date +%s)"
trap 'docker rm -f -v "$container" >/dev/null 2>&1 || true' EXIT   # -v: 되살린 기록이 든 이름 없는 볼륨까지
trap 'exit 1' HUP INT TERM
docker run -d --name "$container" --network none --memory 512m \
	-e POSTGRES_DB=study -e POSTGRES_USER=study -e POSTGRES_HOST_AUTH_METHOD=trust postgres:17-alpine >/dev/null
ready=no
for _ in $(seq 1 120); do
	if docker exec "$container" pg_isready -q -h 127.0.0.1 -U study -d study; then ready=yes; break; fi   # 처음 만드는 동안의 임시 서버는 TCP 를 열지 않는다
	sleep 0.5
done
[ "$ready" = yes ] || { echo "study-db-backup-drill: 임시 postgres 가 60초 안에 뜨지 않았다" >&2; exit 1; }

docker exec -i "$container" pg_restore -U study -d study --no-owner --exit-on-error < "$file"
echo "되살린 백업: ${file##*/}" >&2
docker exec -i "$container" psql -U study -d study -AtX -F ' ' -v ON_ERROR_STOP=1 < "$script_folder/study-db-table-counts.sql"
