-- 표마다 줄 수 한 줄(`<표> <줄 수>`) — psql -AtX -F ' ' 로 읽는다. 되살린 DB 와 원본을 견줄 때 쓴다
SELECT format('SELECT %L, count(*) FROM %I.%I', tablename, schemaname, tablename)
FROM pg_tables WHERE schemaname NOT IN ('pg_catalog', 'information_schema') ORDER BY schemaname, tablename
\gexec
