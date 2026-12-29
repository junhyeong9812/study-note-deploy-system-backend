#!/usr/bin/env bash
# 학습 DB 의 하루 백업을 임시 postgres · redis 컨테이너로 확인한다(1~2분) — 운영 컨테이너 · 볼륨 · data/ 에 닿지 않는다.
#   scripts/study-db-backup-check.sh
#
# 뜨는 쪽과 살피는 쪽은 docker-compose.yml 의 두 서비스가 가진 이미지 · 사용자 · 환경 · 명령 · 마운트를 그대로 읽어 띄운다(백업 폴더의 자리만 바꾼다).
# 시각은 PATH 앞에 둔 가짜 date 로, 기다림은 가짜 sleep 으로 넘긴다 — 되풀이가 한 바퀴 돌 때마다 이 검사의 신호를 기다리므로 몇 초를 어림해 기다리지 않는다.
# pg_dump 의 실패(도중에 죽음 · 잘린 파일 · 매달림)도 그 앞의 가짜로 만든다. 당기는 쪽의 ssh 는 forced command 를 그대로 부르는 가짜다(진짜 sshd 는 띄우지 않는다).
# 띄운 것은 이름에 이 실행의 접미사가 붙고, 성공 · 실패와 무관하게 그 이름으로 지운다. 필요한 것: docker(compose v2) · python3. 실패가 하나라도 있으면 1.
set -uo pipefail

repository="$(cd "$(dirname "$0")/.." && pwd)"
scripts="$repository/scripts"
prefix="study-db-backup-check-$$-$(date +%s)"
work="$(mktemp -d)"
password="check-$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')"
containers=()
failures=0
checks=0

pass() { echo "PASS  $1"; checks=$((checks + 1)); }
fail() { echo "FAIL  $1"; checks=$((checks + 1)); failures=$((failures + 1)); }
same() { if [ "$2" = "$3" ]; then pass "$1"; else fail "$1 — 기대 '$2' · 실제 '$3'"; fi; }
has() { if grep -qF -- "$2" <<<"$3"; then pass "$1"; else fail "$1 — '$2' 가 없다: $3"; fi; }
lacks() { if grep -qF -- "$2" <<<"$3"; then fail "$1 — '$2' 가 있다"; else pass "$1"; fi; }

cleanup() {
	local name
	for name in "${containers[@]}"; do docker rm -f -v "$name" >/dev/null 2>&1; done
	docker network rm "$prefix" >/dev/null 2>&1
	rm -rf "$work"
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM

kst() { TZ=KST-9 date -d "$1" +%s; }
name_at() { echo "study-$(TZ=KST-9 date -d "@$1" +%Y%m%d-%H%M%S).dump"; }
dumps() { (cd "$1" && ls | grep '^study-' | tr '\n' ' '); }

# --- 가짜 date · sleep · pg_dump · ssh --------------------------------------------------------------------------
shim="$work/shim"; host_shim="$work/host-shim"
mkdir -p "$shim" "$host_shim"
cat > "$shim/date" <<'SHIM'
#!/bin/sh
for argument in "$@"; do [ "$argument" = -d ] && exec /bin/date "$@"; done
exec /bin/date -d "@$(cat "${CLOCK:-/clock}/now")" "$@"
SHIM
cat > "$shim/sleep" <<'SHIM'
#!/bin/sh
turn="$(cat /clock/turn)"
echo "$turn" > /clock/waiting
while [ "$(cat /clock/turn)" = "$turn" ]; do /bin/sleep 0.05; done
SHIM
cat > "$shim/pg_dump" <<'SHIM'
#!/bin/sh
echo call >> /clock/dump-calls
for target in "$@"; do [ "${previous:-}" = -f ] && break; previous="$target"; done
case "$(cat /clock/dump-mode)" in
	real) exec /usr/local/bin/pg_dump "$@" ;;
	died) /usr/local/bin/pg_dump "$@"; echo "pg_dump: error: server closed the connection" >&2; exit 1 ;;
	truncated) /usr/local/bin/pg_dump "$@"; size="$(stat -c %s "$target")"; truncate -s $((size - 200)) "$target" ;;
	corrupted) /usr/local/bin/pg_dump "$@"; printf 'broken-in-the-middle' | dd of="$target" bs=1 seek=$(($(stat -c %s "$target") / 2)) conv=notrunc 2>/dev/null ;;
	holed) /usr/local/bin/pg_dump "$@"; size="$(stat -c %s "$target")"; { head -c $((size / 3)) "$target"; tail -c $((size / 3)) "$target"; } > "$target.part"; mv "$target.part" "$target" ;;
	empty) : > "$target" ;;
	hang) echo half > "$target"; echo hanging > /clock/hanging; /bin/sleep 60 ;;
esac
SHIM
cat > "$host_shim/ssh" <<'SHIM'
#!/bin/sh
for request in "$@"; do :; done
echo "$request" >> "$SSH_CALLS"
export SSH_ORIGINAL_COMMAND="$request"
serve() { sh "$SERVE" "$SERVED_FOLDER"; }
case "$SSH_MODE:$request" in
	cut:fetch) serve | head -c 3000; exit 255 ;;                                     # 받다가 끊김
	short:fetch) serve | head -c 3000 ;;                                              # 짧게 받았는데 끝은 성공
	flipped:fetch) serve > "$SSH_CALLS.body"; size="$(stat -c %s "$SSH_CALLS.body")"; head -c $((size - 1)) "$SSH_CALLS.body"; printf '\377' ;;   # 크기는 같고 내용이 다름
	evil-name:fetch) printf '../escaped 4 %s\nevil' "$(printf evil | sha256sum | cut -d ' ' -f 1)" ;;
	no-confirm:confirm*) exit 255 ;;
	*) serve ;;
esac
SHIM
cp "$shim/date" "$host_shim/date"
chmod 755 "$shim"/* "$host_shim"/*

# --- compose 의 두 서비스 ---------------------------------------------------------------------------------------
resolve_compose() {   # resolve_compose [덧붙일 환경 변수 …]
	(cd /tmp && env -i PATH="$PATH" HOME="$HOME" BIND_ADDR=192.0.2.10 LLM_URL=http://192.0.2.11:8000 SYNC_SECRET=fake \
	STUDY_DB_NAME=study STUDY_DB_USER=study STUDY_DB_PASSWORD="$password" STUDY_DB_BACKUP_UID="$(id -u)" STUDY_DB_BACKUP_GID="$(id -g)" "$@" \
	docker compose --env-file /dev/null -p "$prefix" -f "$repository/docker-compose.yml" config --format json)
}
compose_json="$(resolve_compose)" && copy_compose_json="$(resolve_compose STUDY_DB_BACKUP_COPY=on)" || { echo "FAIL  docker compose config" >&2; exit 1; }

start_service() {   # start_service <compose 서비스> <컨테이너> <백업 폴더> <시계 폴더>
	local arguments
	mapfile -d '' -t arguments < <(python3 -c '
import json, sys
service = json.load(sys.stdin)["services"][sys.argv[1]]
out = ["--user", service["user"]]
for key, value in (service.get("environment") or {}).items():
    out += ["-e", f"{key}={value}"]
for mount in service["volumes"]:
    source = sys.argv[2] if mount["target"] == "/backup" else mount["source"]
    suffix = ":ro" if mount.get("read_only") else ""
    out += ["-v", source + ":" + mount["target"] + suffix]
out += [service["image"], *service["command"]]
sys.stdout.write("".join(item + "\0" for item in out))' "$1" "$3" <<<"$compose_json")
	containers+=("$2")
	docker run -d --name "$2" --network "$prefix" -v "$shim:/shim:ro" -v "$4:/clock" \
		-e PATH=/shim:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin "${arguments[@]}" >/dev/null
}

new_clock() {   # new_clock <폴더> <지금>
	mkdir -p "$1"; echo "$2" > "$1/now"; echo 0 > "$1/turn"; echo real > "$1/dump-mode"; : > "$1/dump-calls"
}
settled() {   # settled <시계 폴더> — 되풀이가 이번 바퀴를 마치고 기다리는가(최대 30초)
	local attempt
	for attempt in $(seq 1 600); do
		[ "$(cat "$1/waiting" 2>/dev/null)" = "$(cat "$1/turn")" ] && return 0
		sleep 0.05
	done
	fail "되풀이가 30초 안에 한 바퀴를 마치지 않았다($1)"; return 1
}
at() {   # at <시계 폴더> <지금> — 시각을 옮기고 한 바퀴 돌린다
	echo "$2" > "$1/now.next"; mv "$1/now.next" "$1/now"
	echo $(($(cat "$1/turn") + 1)) > "$1/turn.next"; mv "$1/turn.next" "$1/turn"
	settled "$1"
}
calls() { wc -l < "$1/dump-calls" | tr -d ' '; }

# --- 임시 DB · Redis --------------------------------------------------------------------------------------------
docker network create "$prefix" >/dev/null || exit 1
containers+=("$prefix-postgres" "$prefix-redis")
docker run -d --name "$prefix-postgres" --network "$prefix" --network-alias postgres \
	-e POSTGRES_DB=study -e POSTGRES_USER=study -e POSTGRES_PASSWORD="$password" postgres:17-alpine >/dev/null || exit 1
docker run -d --name "$prefix-redis" --network "$prefix" --network-alias redis redis:7-alpine >/dev/null || exit 1
for _ in $(seq 1 120); do docker exec "$prefix-postgres" pg_isready -q -h 127.0.0.1 -U study -d study && ready=yes && break; sleep 0.5; done
[ "${ready:-no}" = yes ] || { echo "FAIL  임시 postgres 가 뜨지 않았다" >&2; exit 1; }
database() { docker exec -i "$prefix-postgres" psql -U study -d study -AtX -F ' ' -v ON_ERROR_STOP=1 "$@"; }
database -q <<'SQL' || exit 1
CREATE TABLE account (id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, github_id BIGINT NOT NULL UNIQUE);
CREATE TABLE study_visitor (id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, account_id BIGINT);
CREATE TABLE quiz_attempt (attempt_id UUID PRIMARY KEY, visitor_id BIGINT NOT NULL REFERENCES study_visitor (id) ON DELETE CASCADE, answer TEXT);
CREATE TABLE account_session (token_hash TEXT PRIMARY KEY, account_id BIGINT NOT NULL REFERENCES account (id) ON DELETE CASCADE);
CREATE TABLE "Empty Table" (id INT);
INSERT INTO account (github_id) SELECT 1000 + n FROM generate_series(1, 5) n;
INSERT INTO study_visitor (account_id) SELECT n FROM generate_series(1, 5) n;
INSERT INTO account_session SELECT 'session-' || n, n FROM generate_series(1, 5) n;
INSERT INTO quiz_attempt SELECT gen_random_uuid(), 1 + n % 5, '답 ' || md5(n::text) FROM generate_series(1, 1234) n;
SQL

# ================================================================================================================
echo "== 뜨기"
day="$(kst '2027-01-20 04:10:00')"
folder="$work/backup"; clock="$work/clock"; mkdir -p "$folder"
new_clock "$clock" $((day - 60))
expired="$(name_at $((day - 14 * 86400 - 1)))"; kept="$(name_at $((day - 14 * 86400 + 60)))"
echo old > "$folder/$expired"; echo old > "$folder/$kept"
echo mine > "$folder/study-20200101-000000.dump.bak"; echo mine > "$folder/notes-20200101-000000.dump"; echo mine > "$folder/study-20209999-999999.dump"
ln -s notes-20200101-000000.dump "$folder/study-20200101-000000.dump"   # 링크는 컨테이너 안에서도 살아 있게 상대 경로로
echo half > "$folder/.study-20270119-041000.dump.tmp"
backup="$prefix-backup"
start_service study-db-backup "$backup" "$folder" "$clock"; settled "$clock"
same "B1 04:10 앞에는 뜨지 않는다" 0 "$(calls "$clock")"
[ ! -e "$folder/.study-20270119-041000.dump.tmp" ] && pass "B2 강제로 꺼진 앞 실행의 임시 파일을 뜰 때 치운다" || fail "B2 남은 임시 파일이 그대로다"

echo died > "$clock/dump-mode"
before="$(dumps "$folder")"
at "$clock" "$day"
same "B3 뜨다 죽으면 성공한 이름이 생기지 않고 옛 백업도 그대로다(기한 지난 것 포함)" "$before" "$(dumps "$folder")"
same "B4 뜨다 만 임시 파일을 치운다" "" "$(ls -A "$folder" | grep '^\.' || true)"
at "$clock" $((day + 599)); same "B5 실패한 뒤 10분 안에는 다시 하지 않는다" 1 "$(calls "$clock")"
echo truncated > "$clock/dump-mode"; at "$clock" $((day + 600)); same "B6 10분 뒤 다시 한다" 2 "$(calls "$clock")"
same "B7 뒤가 잘린 파일은 성공한 이름을 얻지 못한다" "$before" "$(dumps "$folder")"
echo empty > "$clock/dump-mode"; at "$clock" $((day + 1200))
same "B8 빈 파일은 성공한 이름을 얻지 못한다" "$before" "$(dumps "$folder")"
echo real > "$clock/dump-mode"; at "$clock" $((day + 1800)); same "B9 그날은 세 번까지다" 3 "$(calls "$clock")"
second=$((day + 86400)); offset=0
for mode in corrupted holed died; do
	echo "$mode" > "$clock/dump-mode"; at "$clock" $((second + offset)); offset=$((offset + 600))
	same "B9 $mode: 이튿날 다시 시도해도 성공한 이름이 생기지 않고 옛 백업은 그대로다" "$before $((3 + offset / 600))" "$(dumps "$folder") $(calls "$clock")"
done
logs="$(docker logs "$backup" 2>&1)"
same "B10 실패마다 한 줄" 6 "$(grep -c 'study-db-backup: FAILED' <<<"$logs")"
has "B11 실패의 까닭이 줄에 있다" "FAILED dump attempt=1/3 — pg_dump: error: server closed the connection" "$logs"

echo real > "$clock/dump-mode"
next=$((day + 2 * 86400)); made="$(name_at $((next + 5)))"
at "$clock" $((next + 5))
[ -f "$folder/$made" ] && pass "B12 다음 날 04:10 이 지나면 뜨고 이름은 뜬 때(한국 시각)다" || fail "B12 $made 이 없다: $(dumps "$folder")"
same "B13 백업은 주인만 읽는다" "600 $(id -u)" "$(stat -c '%a %u' "$folder/$made" 2>/dev/null)"
[ ! -e "$folder/$expired" ] && [ ! -e "$folder/$kept" ] && pass "B14 성공한 뒤 14일 넘은 자기 파일을 지운다" || fail "B14 기한 지난 파일이 남았다: $(dumps "$folder")"
same "B15 자기 이름 꼴이 아닌 것 · 링크는 두고 링크 너머도 그대로다" "3 yes mine" \
	"$(ls "$folder" | grep -cE '^(study-20200101-000000\.dump\.bak|notes-20200101-000000\.dump|study-20209999-999999\.dump)$') $([ -L "$folder/study-20200101-000000.dump" ] && echo yes) $(cat "$folder/notes-20200101-000000.dump")"
count="$(calls "$clock")"
at "$clock" $((next + 3600)); same "B16 성공한 날에는 다시 뜨지 않는다" "$count" "$(calls "$clock")"
docker rm -f "$backup" >/dev/null; rm -f "$clock/waiting"
start_service study-db-backup "$backup" "$folder" "$clock"; settled "$clock"
same "B17 다시 띄워도 하루 두 번 뜨지 않는다" "$count" "$(calls "$clock")"

# 기한의 안쪽: 새 백업보다 딱 14일 앞선 것은 남고 1초 더 앞선 것은 지운다
third=$((next + 86400)); edge="$(name_at $((third - 14 * 86400)))"; past="$(name_at $((third - 14 * 86400 - 1)))"
echo old > "$folder/$edge"; echo old > "$folder/$past"
docker rm -f "$backup" >/dev/null; rm -f "$clock/waiting"; echo "$third" > "$clock/now"
start_service study-db-backup "$backup" "$folder" "$clock"; settled "$clock"
[ -f "$folder/$(name_at "$third")" ] && pass "B18 뜰 때 04:10 이 지났고 오늘 몫이 없으면 바로 뜬다" || fail "B18 바로 뜨지 않았다: $(dumps "$folder")"
[ -f "$folder/$edge" ] && [ ! -e "$folder/$past" ] && pass "B19 기한은 14일이다(딱 14일은 남고 1초 넘으면 지운다)" || fail "B19 기한의 경계가 다르다: $(dumps "$folder")"

echo "== 비밀번호와 끝내기"
rm -f "$clock/hanging"; echo hang > "$clock/dump-mode"
echo $((third + 86400)) > "$clock/now"; echo 999 > "$clock/turn"
for _ in $(seq 1 200); do [ -e "$clock/hanging" ] && break; sleep 0.05; done
processes="$(docker top "$backup" -eo pid,args)"
has "P1 뜨는 중의 프로세스 목록을 보고 있다" "pg_dump -Fc" "$processes"
lacks "P2 프로세스 목록에 비밀번호가 없다" "$password" "$processes"
started="$(date +%s%N)"; docker stop -t 20 "$backup" >/dev/null; took=$((($(date +%s%N) - started) / 1000000))
[ "$took" -lt 5000 ] && pass "P3 뜨는 중에도 SIGTERM 에 바로 끝난다(${took}ms)" || fail "P3 끝나는 데 ${took}ms"
same "P4 끝날 때의 종료 코드" 0 "$(docker inspect -f '{{.State.ExitCode}}' "$backup")"
same "P5 끝날 때 뜨다 만 파일을 치운다" "" "$(ls -A "$folder" | grep '^\.' || true)"
lacks "P6 로그에 비밀번호가 없다" "$password" "$logs$(docker logs "$backup" 2>&1)"

# ================================================================================================================
echo "== 되살리기"
counts() { database < "$scripts/study-db-table-counts.sql"; }
expected="$(counts)"
has "R1 줄 수를 세는 SQL 이 표를 모두 센다" "quiz_attempt 1234" "$expected"
same "R2 줄 수를 세는 SQL — 표의 수" 5 "$(wc -l <<<"$expected")"
"$scripts/study-db-backup-drill.sh" "$folder/$made" > "$work/restored" 2>/dev/null & drills="$!"; wait $!; status=$?
same "R3 되살린 표마다의 줄 수가 원본과 같다" "0 $expected" "$status $(cat "$work/restored")"
head -c 2500 "$folder/$made" > "$work/broken.dump"
"$scripts/study-db-backup-drill.sh" "$work/broken.dump" >/dev/null 2>&1 & drills="$drills|$!"
wait $! && fail "R4 깨진 백업의 연습이 성공으로 끝났다" || pass "R4 깨진 백업의 연습은 실패로 끝난다"
same "R5 연습이 자기 컨테이너를 남기지 않는다" "" "$(docker ps -a --format '{{.Names}}' | grep -E "^study-db-backup-drill-($drills)-" || true)"   # 겹쳐 도는 다른 실행의 것은 보지 않는다

# README "되살리는 차례": 새 DB 에 되살린다 → 지금 DB 에 없는 사람을 다시 지운다 → 이름을 맞바꾼다
database -qc "DELETE FROM study_visitor WHERE account_id = 3" -c "DELETE FROM account WHERE id = 3" -c "DELETE FROM study_visitor WHERE id = 5"
docker exec "$prefix-postgres" createdb -U study study_restored
docker exec -i "$prefix-postgres" pg_restore -U study -d study_restored --no-owner --exit-on-error < "$folder/$made"
maintenance() { docker exec "$prefix-postgres" psql -U study -d postgres -qX -v ON_ERROR_STOP=1 "$@"; }
restored_ids() { docker exec "$prefix-postgres" psql -U study -d study_restored -AtXc "SELECT (SELECT string_agg(id::text, ',' ORDER BY id) FROM account) || ' ' || (SELECT string_agg(id::text, ',' ORDER BY id) FROM study_visitor) || ' ' || (SELECT count(*) FROM account_session)"; }
forget() { STUDY_DB_CONTAINER="$prefix-postgres" "$scripts/study-db-forget-removed.sh" "$@" 2>&1; }
untouched="1,2,3,4,5 1,2,3,4,5 5"
refused_forget() {   # refused_forget <이름> <칠 답> <인자…> — 0 이 아닌 코드로 끝나고 되살린 DB 가 그대로다
	local name="$1" answer="$2" output status; shift 2
	output="$(forget "$@" <<<"$answer")"; status=$?
	same "$name" "yes $untouched" "$([ "$status" != 0 ] && echo yes) $(restored_ids)"
}
maintenance -c "ALTER DATABASE study RENAME TO study_away"
refused_forget "F1 지금 DB 를 읽지 못하면 아무것도 지우지 않는다" "5 5" current
maintenance -c "CREATE DATABASE study"
refused_forget "F2 지금 DB 에 표가 없으면 아무것도 지우지 않는다" "5 5" current
database -qc "CREATE TABLE account (id BIGINT)" -c "CREATE TABLE study_visitor (id BIGINT)"
refused_forget "F3 지금 DB 의 표가 비었으면 아무것도 지우지 않는다" "5 5" current
database -qc "INSERT INTO account VALUES (1)"
refused_forget "F4 방문자 표만 비었어도 아무것도 지우지 않는다" "4 5" current
maintenance -c "DROP DATABASE study" -c "ALTER DATABASE study_away RENAME TO study"
refused_forget "F5 확인하지 않으면 지우지 않는다" "" current
refused_forget "F6 다른 수를 치면 지우지 않는다" "5 5" current
refused_forget "F7 번호가 아닌 목록은 받지 않는다" "1 1" ids "3) OR (true" -
docker exec "$prefix-postgres" psql -U study -d study_restored -qXc "CREATE TABLE holder (account_id BIGINT REFERENCES account (id))" -c "INSERT INTO holder VALUES (3)"
refused_forget "F8 지우다 실패하면 앞서 지운 것까지 되돌린다" "1 2" current
docker exec "$prefix-postgres" psql -U study -d study_restored -qXc "DROP TABLE holder"
output="$(forget current <<<"1 2")"; status=$?
has "F9 지우기 전에 몇 개 가운데 몇 개인지 보인다" "방문자  5 가운데 2 : 3,5" "$output"
same "F10 탈퇴한 계정과 기록을 지운 방문자만 지우고 세션은 모두 끊는다" "0 1,2,4,5 1,2,4 0" "$status $(restored_ids)"
output="$(forget ids 4 2 <<<"1 2")"; status=$?
same "F11 로그에서 찾은 번호로도 지운다(계정의 기록 주인까지)" "0 1,2,5 1 0" "$status $(restored_ids)"
maintenance -1 -c "ALTER DATABASE study RENAME TO study_before_restore" -c "ALTER DATABASE study_restored RENAME TO study"
same "F12 맞바꾼 DB 가 운영의 이름으로 읽힌다" 3 "$(database -c "SELECT count(*) FROM account")"

# ================================================================================================================
echo "== 살피기"
redis() { docker exec "$prefix-redis" redis-cli "$@"; }
watched="$work/watched"; watch_clock="$work/watch-clock"; mkdir -p "$watched"
new_clock "$watch_clock" "$next"
echo 1 > "$watched/last-pulled"   # 꺼져 있으면 오래된 last-pulled 도 보지 않는다
watcher="$prefix-watch"
start_service study-db-backup-watch "$watcher" "$watched" "$watch_clock"; settled "$watch_clock"
last_lines() { redis XREVRANGE logs + - COUNT "$1" | grep -E '^(error|info|-:)' | tr '\n' ' '; }
total() { redis XLEN logs; }
same "W1 백업이 없으면 STALE(error) · 사본을 켜지 않았으면 copy=off 이고 오류가 아니다" "error -:study-db-backup-watch:study-db-backup: STALE age=none copy=off " "$(last_lines 1)"
printf 12345 > "$watched/$(name_at "$next")"
at "$watch_clock" $((next + 26 * 3600))
same "W2 딱 26시간은 OK(info)" "info -:study-db-backup-watch:study-db-backup: OK age=26h size=5 copy=off " "$(last_lines 1)"
at "$watch_clock" $((next + 26 * 3600 + 1))
same "W3 26시간을 넘으면 STALE(error)" "error -:study-db-backup-watch:study-db-backup: STALE age=26h size=5 copy=off limit=26h " "$(last_lines 1)"
printf 1 > "$watched/$(name_at $((next + 90 * 86400)))"
at "$watch_clock" $((next + 27 * 3600))
has "W4 앞날의 이름이 오래된 백업을 가리지 않는다" "STALE age=27h size=5" "$(last_lines 1)"
docker rm -f "$watcher" >/dev/null; rm -f "$watch_clock/waiting" "$watched/last-pulled"
compose_json="$copy_compose_json"
start_service study-db-backup-watch "$watcher" "$watched" "$watch_clock"; settled "$watch_clock"
printf 12345 > "$watched/$(name_at $((next + 77 * 3600)))"
at "$watch_clock" $((next + 77 * 3600))   # 켜고 뜬 지 딱 50시간
has "W4 사본을 켠 뒤 50시간까지는 기다린다" "info -:study-db-backup-watch:study-db-backup: OK age=0h size=5 copy=none" "$(last_lines 1)"
at "$watch_clock" $((next + 77 * 3600 + 1))
same "W4 켠 뒤 50시간이 넘도록 한 번도 없으면 COPY-STALE(error)" "error -:study-db-backup-watch:study-db-backup: COPY-STALE age=none limit=50h " "$(last_lines 1)"
now=$((next + 100 * 3600)); printf 123 > "$watched/$(name_at $((now - 3600)))"
echo "$((now - 50 * 3600)) x" > "$watched/last-pulled"; before_total="$(total)"; at "$watch_clock" "$now"
same "W5 사본이 딱 50시간이면 한 줄에 함께" "1 info -:study-db-backup-watch:study-db-backup: OK age=1h size=3 copy=50h " "$(($(total) - before_total)) $(last_lines 1)"
at "$watch_clock" $((now + 1))
same "W6 50시간을 넘으면 COPY-STALE(error)" "error -:study-db-backup-watch:study-db-backup: COPY-STALE age=50h limit=50h " "$(last_lines 1)"
echo broken > "$watched/last-pulled"; at "$watch_clock" $((now + 2))
has "W7 읽히지 않는 last-pulled 도 COPY-STALE" "error -:study-db-backup-watch:study-db-backup: COPY-STALE" "$(last_lines 1)"
docker exec "$watcher" sh -c ': > /backup/written' 2>/dev/null && fail "W8 살피는 쪽이 백업 폴더에 쓸 수 있다" || pass "W8 살피는 쪽은 백업 폴더에 쓰지 못한다"
started="$(date +%s%N)"; docker stop -t 20 "$watcher" >/dev/null; took=$((($(date +%s%N) - started) / 1000000))
[ "$took" -lt 5000 ] && pass "W9 SIGTERM 에 바로 끝난다(${took}ms)" || fail "W9 끝나는 데 ${took}ms"

# ================================================================================================================
echo "== 다른 서버의 사본"
served="$work/served"; copies="$work/copies"; pull_clock="$work/pull-clock"
mkdir -p "$served" "$copies" "$pull_clock"; echo "$((next + 7200))" > "$pull_clock/now"
cp -p "$folder/$made" "$served/"; echo older > "$served/$(name_at "$day")"
serve() {   # serve <받은 말> → 출력, 끝에 rc=
	CLOCK="$pull_clock" PATH="$host_shim:$PATH" SSH_ORIGINAL_COMMAND="$1" sh "$scripts/study-db-backup-serve.sh" "$served" 2>&1 | tr -d '\0'; echo "rc=${PIPESTATUS[0]}"
}
listing() { (cd "$1" && find . -type f -exec sha256sum {} + | sort); }
before="$(listing "$served")"
# 이 말들은 이 컴퓨터에서 돈다 — serve 가 고장 나 실행하더라도 해가 없는 것만 넣는다(지우거나 바꾸는 명령을 넣지 않는다)
refused=0; requests=("" "ls" "id" "fetch /etc/hostname" "fetch; id" "FETCH" "confirm" "confirm " "confirm ../../x y" "confirm $made" "confirm $made \$(id)" "confirm $made"$'\nid' "cat /etc/hostname")
for request in "${requests[@]}"; do
	answer="$(serve "$request")"
	if grep -q '^rc=0$' <<<"$answer" || grep -qE 'uid=|root:' <<<"$answer"; then fail "C1 거절하지 않았다: '$request' → $answer"; else refused=$((refused + 1)); fi
done
same "C1 fetch · 맞는 confirm 이 아닌 말은 모두 거절한다" "${#requests[@]}" "$refused"
same "C2 거절한 말은 아무 파일도 바꾸지 않는다" "$before" "$(listing "$served")"

pull() {   # pull <ssh 의 갈래>
	CLOCK="$pull_clock" PATH="$host_shim:$PATH" SSH_MODE="$1" SSH_CALLS="$work/ssh-calls" SERVE="$scripts/study-db-backup-serve.sh" SERVED_FOLDER="$served" \
		sh "$scripts/study-db-backup-pull.sh" backup@source.invalid "$work/key" "$copies" 2>&1
}
old_copy="$(name_at $((next - 20 * 86400)))"; echo old > "$copies/$old_copy"; echo mine > "$copies/notes.txt"
for kind in cut short flipped evil-name; do
	: > "$work/ssh-calls"
	output="$(pull "$kind")"; status=$?
	same "C3 $kind: 실패로 끝나고, 이름도 확인도 last-pulled 도 없고, 옛 사본은 그대로다" "1 1 0 no $old_copy  no" \
		"$status $(grep -c FAILED <<<"$output") $(grep -c confirm "$work/ssh-calls") $([ -e "$served/last-pulled" ] && echo yes || echo no) $(dumps "$copies") $([ -e "$work/escaped" ] && echo yes || echo no)"
done
same "C4 실패한 당기기가 임시 파일을 남기지 않는다" "" "$(ls -A "$copies" | grep '^\.' || true)"
pull no-confirm >/dev/null; same "C5 확인을 알리지 못하면 실패로 끝나고 last-pulled 가 없다" "1 no" "$? $([ -e "$served/last-pulled" ] && echo yes || echo no)"
echo old > "$copies/$old_copy"
output="$(pull good)"; status=$?
same "C6 가장 새 백업을 받아 같은 내용으로 둔다" "0 $(sha256sum < "$served/$made")" "$status $(sha256sum < "$copies/$made" 2>/dev/null)"
same "C7 last-pulled 에 받은 때와 이름을 적는다" "$((next + 7200)) $made" "$(cat "$served/last-pulled" 2>/dev/null)"
same "C8 14일 지난 자기 사본만 지운다" "$made  yes" "$(dumps "$copies") $([ -e "$copies/notes.txt" ] && echo yes)"
same "C9 사본은 주인만 읽는다" 600 "$(stat -c %a "$copies/$made" 2>/dev/null)"
echo old > "$copies/$(name_at $((next - 10 * 86400)))"; echo $((next + 30 * 86400)) > "$pull_clock/now"
pull good >/dev/null
same "C10 새 백업이 나오지 않는 동안에는 다시 당겨도 옛 사본을 지우지 않는다" "$(name_at $((next - 10 * 86400))) $made " "$(dumps "$copies")"

echo
echo "검사 $checks · 실패 $failures"
[ "$failures" = 0 ]
