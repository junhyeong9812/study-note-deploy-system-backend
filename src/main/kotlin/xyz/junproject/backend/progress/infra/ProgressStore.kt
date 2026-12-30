package xyz.junproject.backend.progress.infra

import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.EmptyResultDataAccessException
import org.springframework.jdbc.CannotGetJdbcConnectionException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.usecase.AccountApplication
import xyz.junproject.backend.progress.usecase.AccountEdit
import xyz.junproject.backend.progress.usecase.AccountListing
import xyz.junproject.backend.progress.usecase.AccountLogin
import xyz.junproject.backend.progress.usecase.AccountMergeResult
import xyz.junproject.backend.progress.usecase.AccountRefusal
import xyz.junproject.backend.progress.usecase.AccountRow
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.AttemptSummary
import xyz.junproject.backend.progress.usecase.ContrastVerdict
import xyz.junproject.backend.progress.usecase.DroppedUnits
import xyz.junproject.backend.progress.usecase.GradedQuestionAttempts
import xyz.junproject.backend.progress.usecase.OpinionSource
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.QUESTION_ANSWERS
import xyz.junproject.backend.progress.usecase.QuestionAttempts
import xyz.junproject.backend.progress.usecase.QuizOpinion
import xyz.junproject.backend.progress.usecase.ReadingMark
import xyz.junproject.backend.progress.usecase.ReadingMarkWrite
import xyz.junproject.backend.progress.usecase.NewReviewAttempt
import xyz.junproject.backend.progress.usecase.ReviewAttemptRecord
import xyz.junproject.backend.progress.usecase.ReviewQuestionKey
import xyz.junproject.backend.progress.usecase.ReviewRecords
import xyz.junproject.backend.progress.usecase.SessionVisitor
import xyz.junproject.backend.progress.usecase.StoredAttempt
import xyz.junproject.backend.progress.usecase.ElementCheckSource
import xyz.junproject.backend.progress.usecase.NewStudyAttempt
import xyz.junproject.backend.progress.usecase.StudyAttemptKind
import xyz.junproject.backend.progress.usecase.StudyAttemptRecord
import xyz.junproject.backend.progress.usecase.StudyConnection
import xyz.junproject.backend.progress.usecase.StudyContrast
import xyz.junproject.backend.progress.usecase.StudyDailyCount
import xyz.junproject.backend.progress.usecase.StudyElementCheck
import xyz.junproject.backend.progress.usecase.StudyHint
import xyz.junproject.backend.progress.usecase.StudyRetrieveSession
import xyz.junproject.backend.progress.usecase.StudyRowOwner
import xyz.junproject.backend.progress.usecase.StudyPrediction
import xyz.junproject.backend.progress.usecase.StudyTopicRecords
import xyz.junproject.backend.progress.usecase.StudyWrite
import xyz.junproject.backend.progress.usecase.StudyWriteResult
import xyz.junproject.backend.progress.usecase.TopicDayAttempts
import xyz.junproject.backend.progress.usecase.TopicReport
import xyz.junproject.backend.progress.usecase.TopicReportKind
import xyz.junproject.backend.progress.usecase.TopicReportWrite
import xyz.junproject.backend.progress.usecase.Visitor
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** 계정의 트랜잭션(합치기 · 기록 지우기 · 계정 지우기)이 지나는 자리 — 테스트가 그 자리에서 멈추거나 실패시킨다(기록 지우기는 [AFTER_FIRST_LOCK] 만, 계정 지우기는 처음과 끝만 지난다) */
enum class AccountTransactionStage { AFTER_FIRST_LOCK, AFTER_VISITORS_LOCKED, AFTER_ATTEMPTS_LOCKED, BEFORE_COMMIT }

/**
 * PostgreSQL 저장소 — 표 study_visitor · quiz_attempt · quiz_grade · reading_mark · quiz_opinion · study_prediction · study_contrast · 인출(S3b)의 표 · review_attempt · topic_report · 계정의 account · account_session(깃 저장의 표 git_record — 쓰는 쪽은 GitRecordStore — 와 실습의 표 practice_submission · practice_baseline · practice_review 도 여기서 만든다 — 쓰는 쪽은 PracticeStore).
 * 표는 처음 닿을 때 만든다(만들기에 성공하기 전까지는 호출마다 다시 시도한다) — 뜬 직후의 미리 만들기는 설정이 부른다.
 * DB 에 닿지 못하면([couldNotConnect]) [unavailablePause] 동안은 DB 에 닿아 보지 않고 곧바로 실패한다(명세 15 · 16) — 요청마다 풀 대기(2초)를 치르지 않게.
 * 풀이 바닥나 기다리다 넘은 것 · SQL 오류는 그 요청만 실패한다(쉼을 걸지 않는다). 쉼은 흐른 시간([nanoTime])으로 잰다.
 * 시도 · 채점은 덧붙이기만 한다: 같은 번호는 `ON CONFLICT DO NOTHING` 뒤 다시 읽는다(고치지 않는다). 읽음 표시도 덧붙이기만 한다.
 * 예외는 로그인의 합치기([mergeIntoAccount])다 — 기록 줄의 주인(visitor_id)을 바꾸고 겹친 단계 학습 단위의 오래된 쪽을 지운다.
 * 계정 줄과 방문자 줄을 함께 잠그는 트랜잭션(합치기 · [deleteAccountRecords] · 계정 지우기)은 계정 줄 → 방문자 줄(번호 차례) → 시도 줄(번호 차례)로 잠근다(교착 방지).
 */
class ProgressStore(
    private val jdbc: JdbcTemplate,
    /** DB 에 닿지 못한([couldNotConnect]) 직후 이 동안은 풀을 기다리지 않고 곧바로 DataAccessException 으로 실패한다(명세 15 — 짧은 쉼) */
    private val unavailablePause: Duration = Duration.ofSeconds(5),
    /** 쉼을 재는 흐른 시간(나노초, System.nanoTime 꼴 — 명세 16). 벽시계가 뒤로 가도 쉼이 길어지지 않는다 */
    private val nanoTime: () -> Long = System::nanoTime,
    private val mergeHook: (AccountTransactionStage) -> Unit = {},
    private val deleteHook: (AccountTransactionStage) -> Unit = {},
) : ProgressRecords {
    internal companion object {
        /** 표 만들기를 줄 세우는 잠금 번호 — 두 자리가 동시에 `CREATE ... IF NOT EXISTS` 를 돌리면 카탈로그 키 충돌로 한쪽이 깨진다(실측) */
        const val SCHEMA_LOCK = 7_310_250_001L
        /** 보관 삭제를 줄 세우는 잠금 번호 — 두 자리가 같은 줄들을 지우며 서로 기다리다 교착하지 않게 */
        const val PURGE_LOCK = 7_310_250_002L
        /** 가입 신청의 세기와 넣기를 줄 세우는 잠금 번호 — 동시에 온 신청이 상한을 넘지 않게 */
        const val APPLICATION_LOCK = 7_310_250_003L

        /** 기본값이 닫힌 쪽이다 — 이 칸을 모르는 옛 코드가 만든 줄도 신청으로 남는다(허용 목록의 계정은 목록으로 들어온다) */
        private const val STATUS_COLUMN = "status TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'approved', 'rejected', 'suspended'))"
        private const val STATUS_CHANGED_AT_COLUMN = "status_changed_at TIMESTAMPTZ"

        /** 상태의 칸이 없던 계정 표인가 — 표가 아직 없으면 [SCHEMA] 가 칸까지 만든다 */
        private const val LACKS_STATUS_COLUMNS = "SELECT to_regclass('account') IS NOT NULL AND (SELECT count(*) FROM pg_attribute " +
            "WHERE attrelid = to_regclass('account') AND attname IN ('status', 'status_changed_at') AND NOT attisdropped) < 2"

        /**
         * 옛 계정 표에 상태의 칸을 더한다. 칸 더하기는 칸이 이미 있어도 표를 통째로 잠그고, 기다리는 동안 뒤에 온 조회까지 세운다 — 그래서 없을 때만 부르고 기다림을 짧게 끊는다
         * (풀을 기다리는 상한 2초보다 짧다). 끊기면 표 준비 전체가 실패하고 다음 사용이 다시 한다. 표를 잠근 채 다른 표를 오래 기다리지 않게 이 상한은 준비가 끝날 때까지 남긴다
         */
        val ADD_STATUS_COLUMNS = listOf(
            "SET LOCAL lock_timeout = '1s'",
            "ALTER TABLE account ADD COLUMN IF NOT EXISTS $STATUS_COLUMN, ADD COLUMN IF NOT EXISTS $STATUS_CHANGED_AT_COLUMN",
        )

        /** 계정 표는 있는데 깃 기록의 표가 없는가 — 계정 표도 없으면 겹칠 로그인이 없다 */
        private const val LACKS_GIT_RECORD = "SELECT to_regclass('account') IS NOT NULL AND to_regclass('git_record') IS NULL"

        /**
         * `git_record` 의 `REFERENCES account` 는 계정 표를 잠근다 — 다른 표를 쥔 뒤에 기다리면 계정 줄부터 잠그는 로그인과 교착한다(재현됨). 그래서 만들 때만 맨 앞에서 먼저 잠근다.
         * EXCLUSIVE 여야 탈퇴 · 계정 지우기의 `FOR UPDATE` 도 막아 서로 기다리지 않는다. 보통의 조회는 막지 않는다.
         * 기다림의 상한은 [ADD_STATUS_COLUMNS] 와 같은 까닭이다
         */
        private val LOCK_ACCOUNT_FIRST = listOf("SET LOCAL lock_timeout = '1s'", "LOCK TABLE account IN EXCLUSIVE MODE")

        val SCHEMA = listOf(
            // 계정 — GitHub 의 숫자 id 가 열쇠(login 은 바뀐다 — 표시용이고 꼴이 틀리면 NULL)
            """
            CREATE TABLE IF NOT EXISTS account (
                id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                github_id     BIGINT NOT NULL UNIQUE,
                github_login  TEXT,
                created_at    TIMESTAMPTZ NOT NULL,
                last_login_at TIMESTAMPTZ NOT NULL,
                $STATUS_COLUMN,
                $STATUS_CHANGED_AT_COLUMN
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS study_visitor (
                id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                token_hash    TEXT NOT NULL UNIQUE,
                account_id    BIGINT,
                last_visit_on DATE NOT NULL,
                created_at    TIMESTAMPTZ NOT NULL
            )
            """,
            "COMMENT ON COLUMN study_visitor.account_id IS '계정의 기록 주인 — token_hash 는 account:<계정 id> 이고 토큰으로 찾지 않는다'",
            "CREATE INDEX IF NOT EXISTS study_visitor_last_visit_on ON study_visitor (last_visit_on)",
            """
            CREATE TABLE IF NOT EXISTS quiz_attempt (
                attempt_id      UUID PRIMARY KEY,
                visitor_id      BIGINT NOT NULL REFERENCES study_visitor (id) ON DELETE CASCADE,
                topic_path      TEXT NOT NULL,
                question_number INT NOT NULL,
                answer          TEXT NOT NULL,
                content_sha     TEXT NOT NULL,
                question_hash   TEXT NOT NULL,
                submitted_at    TIMESTAMPTZ NOT NULL
            )
            """,
            "CREATE INDEX IF NOT EXISTS quiz_attempt_visitor_submitted ON quiz_attempt (visitor_id, submitted_at)",
            // 주제 단위 읽기(질문 목록 · 다시 보기) — IF NOT EXISTS 라 이미 있는 DB 에도 다음 기동의 표 준비가 붙인다(명세 18.2)
            "CREATE INDEX IF NOT EXISTS quiz_attempt_visitor_topic ON quiz_attempt (visitor_id, topic_path)",
            """
            CREATE TABLE IF NOT EXISTS quiz_grade (
                attempt_id UUID PRIMARY KEY REFERENCES quiz_attempt (attempt_id) ON DELETE CASCADE,
                grade      TEXT NOT NULL CHECK (grade IN ('CORRECT', 'PARTIAL', 'WRONG')),
                graded_at  TIMESTAMPTZ NOT NULL
            )
            """,
            // 실습의 기록(명세 ⑭ §19 · §20 — 쓰는 쪽은 PracticeStore). 주인은 한 사람이라 방문자 표에 묶지 않는다(쿠키를 지워도 남는다)
            """
            CREATE TABLE IF NOT EXISTS practice_submission (
                submission_id     UUID PRIMARY KEY,
                problem_path      TEXT NOT NULL,
                content_sha       TEXT NOT NULL,
                status            TEXT NOT NULL CHECK (status IN ('passed', 'failed', 'incomplete', 'timeout', 'memory_exceeded', 'rejected')),
                reason            TEXT,
                tests             JSONB NOT NULL,
                output            TEXT NOT NULL,
                output_truncated  BOOLEAN NOT NULL,
                overwritten_paths JSONB NOT NULL,
                rejected_paths    JSONB NOT NULL,
                files             JSONB NOT NULL,
                duration_ms       BIGINT NOT NULL,
                runtime           TEXT,
                submitted_at      TIMESTAMPTZ NOT NULL
            )
            """,
            "CREATE INDEX IF NOT EXISTS practice_submission_problem_submitted ON practice_submission (problem_path, submitted_at)",
            """
            CREATE TABLE IF NOT EXISTS practice_baseline (
                problem_path   TEXT NOT NULL,
                content_sha    TEXT NOT NULL,
                baseline_epoch TEXT NOT NULL,
                expected_tests JSONB NOT NULL,
                created_at     TIMESTAMPTZ NOT NULL,
                PRIMARY KEY (problem_path, content_sha, baseline_epoch)
            )
            """,
            // 제출 하나에 하나인 Claude 의 의견 — 제출이 50개 밖으로 밀려 지워지면 함께 지워진다
            """
            CREATE TABLE IF NOT EXISTS practice_review (
                submission_id UUID PRIMARY KEY REFERENCES practice_submission (submission_id) ON DELETE CASCADE,
                review        JSONB NOT NULL,
                created_at    TIMESTAMPTZ NOT NULL
            )
            """,
            // 읽음 표시(⑩ S4 조각 2) — 덧붙이기만 한다. 상태 = 주제마다 mark_id 가 가장 큰 줄(쓰기가 방문자 줄의 잠금 아래에서 매겨 커밋 차례와 같다).
            // IF NOT EXISTS 라 이미 있는 DB 에도 다음 기동의 표 준비(또는 첫 사용)가 붙인다 — 다른 표는 건드리지 않는다
            """
            CREATE TABLE IF NOT EXISTS reading_mark (
                mark_id    BIGSERIAL PRIMARY KEY,
                visitor_id BIGINT NOT NULL REFERENCES study_visitor (id) ON DELETE CASCADE,
                topic_path TEXT NOT NULL,
                is_read    BOOLEAN NOT NULL,
                marked_at  TIMESTAMPTZ NOT NULL
            )
            """,
            "CREATE INDEX IF NOT EXISTS reading_mark_visitor_topic ON reading_mark (visitor_id, topic_path)",
            // 채점 의견(⑩ S4 조각 3) — 시도 하나에 한 줄 · 넣기만 한다(처음 것이 남는다). 시도가 지워지면(내 기록 지우기 · 1년 삭제) 함께 지워진다.
            // IF NOT EXISTS 라 이미 있는 DB 에도 다음 기동의 표 준비(또는 첫 사용)가 붙인다 — 다른 표는 건드리지 않는다
            """
            CREATE TABLE IF NOT EXISTS quiz_opinion (
                attempt_id      UUID PRIMARY KEY REFERENCES quiz_attempt (attempt_id) ON DELETE CASCADE,
                opinion         TEXT NOT NULL,
                suggested_grade TEXT CHECK (suggested_grade IN ('CORRECT', 'PARTIAL', 'WRONG')),
                source          TEXT NOT NULL CHECK (source IN ('local', 'claude')),
                created_at      TIMESTAMPTZ NOT NULL
            )
            """,
            // 단계 학습의 예측 · 대조(절 단위 학습 프로세스 S3a) — 방문자 · 주제 · 절마다 하나 · 넣기만 한다(처음 것이 남는다).
            // 방문자가 지워지면(내 기록 지우기 · 1년 삭제) 함께 지워진다. IF NOT EXISTS 라 이미 있는 DB 에도 붙는다 — 다른 표는 건드리지 않는다
            """
            CREATE TABLE IF NOT EXISTS study_prediction (
                prediction_id UUID PRIMARY KEY,
                visitor_id    BIGINT NOT NULL REFERENCES study_visitor (id) ON DELETE CASCADE,
                topic_path    TEXT NOT NULL,
                section_id    TEXT NOT NULL,
                study_sha     TEXT NOT NULL,
                prediction    TEXT NOT NULL,
                submitted_at  TIMESTAMPTZ NOT NULL,
                UNIQUE (visitor_id, topic_path, section_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS study_contrast (
                contrast_id  UUID PRIMARY KEY,
                visitor_id   BIGINT NOT NULL REFERENCES study_visitor (id) ON DELETE CASCADE,
                topic_path   TEXT NOT NULL,
                section_id   TEXT NOT NULL,
                verdict      TEXT NOT NULL CHECK (verdict IN ('SAME', 'SAME_DIRECTION', 'DIFFERENT')),
                explanation  TEXT,
                submitted_at TIMESTAMPTZ NOT NULL,
                UNIQUE (visitor_id, topic_path, section_id)
            )
            """,
            // 단계 학습의 인출 · 통합(S3b) — 넣기만 한다(고치는 SQL 이 없다). 학습 시도는 기존 quiz_attempt 의 줄에 붙는다(그 시도가 지워지면 함께) ·
            // 힌트 · 연결 쓰기는 방문자에 붙는다. element_count = 그 시도 때의 요소 수(옛 판을 읽지 못할 때 견준다). IF NOT EXISTS — 다른 표는 건드리지 않는다
            """
            CREATE TABLE IF NOT EXISTS study_attempt (
                attempt_id    UUID PRIMARY KEY REFERENCES quiz_attempt (attempt_id) ON DELETE CASCADE,
                kind          TEXT NOT NULL CHECK (kind IN ('ANSWER', 'GIVE_UP')),
                round         TEXT NOT NULL DEFAULT 'learn',
                ordinal       INT NOT NULL,
                hints_used    INT NOT NULL,
                study_sha     TEXT NOT NULL,
                element_count INT,
                submitted_at  TIMESTAMPTZ NOT NULL
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS study_hint (
                hint_id         UUID PRIMARY KEY,
                visitor_id      BIGINT NOT NULL REFERENCES study_visitor (id) ON DELETE CASCADE,
                topic_path      TEXT NOT NULL,
                question_number INT NOT NULL,
                round           TEXT NOT NULL DEFAULT 'learn',
                slot            INT NOT NULL,
                draft           TEXT NOT NULL,
                opened_at       TIMESTAMPTZ NOT NULL,
                UNIQUE (visitor_id, topic_path, question_number, round, slot)
            )
            """,
            "CREATE INDEX IF NOT EXISTS study_hint_visitor_opened ON study_hint (visitor_id, opened_at)",
            """
            CREATE TABLE IF NOT EXISTS study_element_check (
                attempt_id UUID NOT NULL REFERENCES study_attempt (attempt_id) ON DELETE CASCADE,
                source     TEXT NOT NULL CHECK (source IN ('claude', 'learner')),
                element_no INT NOT NULL,
                present    BOOLEAN,
                quote      TEXT,
                created_at TIMESTAMPTZ NOT NULL,
                PRIMARY KEY (attempt_id, source, element_no)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS study_connection (
                connection_id UUID PRIMARY KEY,
                visitor_id    BIGINT NOT NULL REFERENCES study_visitor (id) ON DELETE CASCADE,
                topic_path    TEXT NOT NULL,
                slot          INT NOT NULL,
                text          TEXT NOT NULL,
                submitted_at  TIMESTAMPTZ NOT NULL,
                UNIQUE (visitor_id, topic_path, slot)
            )
            """,
            "CREATE INDEX IF NOT EXISTS study_connection_visitor_submitted ON study_connection (visitor_id, submitted_at)",
            // 오늘의 복습(S4) — 복습 화면에서 낸 시도의 표시. variant = 보인 바꾼 질문의 번호(0 부터 · NULL 이면 원래 질문). 시도가 지워지면 함께 ·
            // 넣기만 한다. IF NOT EXISTS — 다른 표는 건드리지 않는다
            """
            CREATE TABLE IF NOT EXISTS review_attempt (
                attempt_id   UUID PRIMARY KEY REFERENCES quiz_attempt (attempt_id) ON DELETE CASCADE,
                variant      INT,
                submitted_at TIMESTAMPTZ NOT NULL,
                give_up_id   UUID UNIQUE
            )
            """,
            // 채점 대기 중 포기한 요청의 번호(S4 고침 2 의 3) — 위의 표를 먼저 만든 DB 에도
            "ALTER TABLE review_attempt ADD COLUMN IF NOT EXISTS give_up_id UUID UNIQUE",
            // 주제의 보고(⑩ S4 조각 4 · T6a) — 덧붙이기만 한다(고치는 SQL 이 없다). 같은 (방문자, 주제, 종류, 판)은 한 줄.
            // 방문자가 지워지면(내 기록 지우기 · 1년 삭제) 함께 지워진다. 방문자의 조회는 UNIQUE 의 앞 칸(visitor_id)으로 찾는다
            """
            CREATE TABLE IF NOT EXISTS topic_report (
                report_id   UUID PRIMARY KEY,
                visitor_id  BIGINT NOT NULL REFERENCES study_visitor (id) ON DELETE CASCADE,
                topic_path  TEXT NOT NULL,
                kind        TEXT NOT NULL CHECK (kind IN ('study_done', 'path_completed')),
                version     TEXT NOT NULL,
                content_sha TEXT NOT NULL,
                metrics     JSONB NOT NULL,
                created_at  TIMESTAMPTZ NOT NULL,
                UNIQUE (visitor_id, topic_path, kind, version)
            )
            """,
            // 세션 — 토큰의 해시만 둔다. visitor_id = 그 계정의 기록 주인 — 지워지면(내 기록 지우기) 세션도 함께 지워져 모든 기기에서 로그아웃된다
            """
            CREATE TABLE IF NOT EXISTS account_session (
                token_hash TEXT PRIMARY KEY,
                account_id BIGINT NOT NULL REFERENCES account (id) ON DELETE CASCADE,
                visitor_id BIGINT NOT NULL REFERENCES study_visitor (id) ON DELETE CASCADE,
                created_at TIMESTAMPTZ NOT NULL,
                expires_at TIMESTAMPTZ NOT NULL
            )
            """,
            "CREATE INDEX IF NOT EXISTS account_session_visitor ON account_session (visitor_id)",
            "CREATE INDEX IF NOT EXISTS account_session_expires ON account_session (expires_at)",
            // 깃 저장의 연결 — 방문자가 아니라 계정에 붙는다(내 기록 지우기 뒤에도 남고 [RECORD_TABLES] 에 들지 않는다). 토큰은 두지 않는다.
            // link_id = 연결할 때마다 새 번호 · last_attempt_at = 마지막 저장을 시작한 때 · next_save_at = 자동 저장이 다음에 할 때
            """
            CREATE TABLE IF NOT EXISTS git_record (
                account_id      BIGINT PRIMARY KEY REFERENCES account (id) ON DELETE CASCADE,
                link_id         UUID NOT NULL,
                installation_id BIGINT NOT NULL,
                repository_id   BIGINT NOT NULL,
                repository_name TEXT NOT NULL,
                is_private      BOOLEAN NOT NULL,
                state           TEXT NOT NULL CHECK (state IN ('linked', 'stopped')),
                reason          TEXT,
                failures        INT NOT NULL DEFAULT 0,
                next_save_at    TIMESTAMPTZ NOT NULL,
                claim_id        UUID,
                claimed_until   TIMESTAMPTZ,
                last_attempt_at TIMESTAMPTZ,
                last_success_at TIMESTAMPTZ,
                last_commit_sha TEXT
            )
            """,
        )

        /**
         * 합치기가 옮기는 기록 표 — [SCHEMA] 에서 `visitor_id … REFERENCES study_visitor` 를 가진 표 가운데 account_session 을 뺀 전부.
         * 방문자에 매인 표를 더하면 여기에도 더한다: 빠진 표의 줄은 합치기가 브라우저의 방문자 줄을 지울 때 함께 사라진다
         */
        val RECORD_TABLES = listOf("quiz_attempt", "reading_mark", "study_prediction", "study_contrast", "study_hint", "study_connection", "topic_report")

        /** 계정의 기록 주인의 token_hash — `:` 가 들어 있어 어떤 토큰의 해시(16진수)와도 같지 않다 · UNIQUE 가 계정마다 하나로 지킨다 */
        fun accountTokenHash(accountId: Long): String = "account:$accountId"

        /**
         * 두 기록을 합칠 때 한쪽만 남기는 단계 학습의 단위. [rows] = 단위에 든 줄(visitor_id · 열쇠 칸 · 쓴 시각 written_at) · [keyColumns] = 열쇠 칸과 그 형 ·
         * [deletions] = 진 쪽의 줄을 지우는 자리(`DELETE FROM` 뒤 — 방문자와 열쇠의 조건이 이어 붙는다).
         * 단위의 열쇠는 그 표의 UNIQUE 를 덮는다 — 그래서 남은 줄을 옮길 때 키가 겹치지 않는다
         */
        enum class StudyUnit(val word: String, val keyColumns: List<Pair<String, String>>, val rows: String, val deletions: List<String>) {
            SECTION("section", listOf("topic_path" to "text", "section_id" to "text"),
                "SELECT visitor_id, topic_path, section_id, submitted_at AS written_at FROM study_prediction " +
                    "UNION ALL SELECT visitor_id, topic_path, section_id, submitted_at FROM study_contrast",
                listOf("study_prediction WHERE", "study_contrast WHERE")),
            /**
             * 힌트와 학습 흐름의 시도 — 시도를 지우면 그 채점 · 의견 · 요소 확인도 딸려 지워진다. 위키 · 복습의 시도는 들지 않는다.
             * RETRY 에서의 포기는 새 시도 없이 학습자의 0번 요소 확인 한 줄로만 남으므로 그 줄의 시각도 쓴 시각이다(Claude 의 제안은 학습자의 행동이 아니라 들지 않는다)
             */
            QUESTION("question", listOf("topic_path" to "text", "question_number" to "int4"),
                "SELECT visitor_id, topic_path, question_number, opened_at AS written_at FROM study_hint " +
                    "UNION ALL SELECT a.visitor_id, a.topic_path, a.question_number, GREATEST(a.submitted_at, g.graded_at) FROM quiz_attempt a " +
                    "JOIN study_attempt s ON s.attempt_id = a.attempt_id AND s.round = 'learn' LEFT JOIN quiz_grade g ON g.attempt_id = a.attempt_id " +
                    "UNION ALL SELECT a.visitor_id, a.topic_path, a.question_number, c.created_at FROM study_element_check c " +
                    "JOIN study_attempt s ON s.attempt_id = c.attempt_id AND s.round = 'learn' JOIN quiz_attempt a ON a.attempt_id = c.attempt_id " +
                    "WHERE c.source = 'learner' AND c.element_no = 0",
                listOf("study_hint WHERE",
                    "quiz_attempt WHERE EXISTS (SELECT 1 FROM study_attempt s WHERE s.attempt_id = quiz_attempt.attempt_id AND s.round = 'learn') AND")),
            CONNECTION("connection", listOf("topic_path" to "text"),
                "SELECT visitor_id, topic_path, submitted_at AS written_at FROM study_connection", listOf("study_connection WHERE")),
            REPORT("report", listOf("topic_path" to "text", "kind" to "text", "version" to "text"),
                "SELECT visitor_id, topic_path, kind, version, created_at AS written_at FROM topic_report", listOf("topic_report WHERE")),
        }

        /**
         * 지워질 수 있는 학습 흐름의 시도를 번호의 차례로 잠근다 — 두 쪽에 다 학습 흐름의 줄이 있는 주제의 것. 채점 · 의견은 방문자 줄을 잠그지 않고 시도에만 매여
         * 들어오므로, 쓴 시각을 읽기 **전에** 잠가야 "성공이라고 답한 뒤 지워지는" 줄이 없다(먼저 커밋한 것은 판정에 들고, 뒤에 온 것은 합치기의 끝을 기다린다)
         */
        fun lockOverlappingAttempts(connection: Connection, source: Long, target: Long) {
            connection.prepareStatement(
                "SELECT a.attempt_id FROM quiz_attempt a JOIN study_attempt s ON s.attempt_id = a.attempt_id AND s.round = 'learn' " +
                    "WHERE a.visitor_id IN (?, ?) AND a.topic_path IN (SELECT topic_path FROM (${StudyUnit.QUESTION.rows}) unit_row " +
                    "WHERE visitor_id IN (?, ?) GROUP BY topic_path HAVING count(DISTINCT visitor_id) = 2) ORDER BY a.attempt_id FOR UPDATE OF a",
            ).use { statement ->
                listOf(source, target, source, target).forEachIndexed { index, visitorId -> statement.setLong(index + 1, visitorId) }
                statement.executeQuery().close()
            }
        }

        /** 두 쪽에 다 있는 [unit] 마다 더 최근에 쓴 쪽만 남긴다(같으면 [target]) — 진 쪽의 줄을 지우고 지운 단위의 수를 돌려준다 */
        fun dropOlderUnits(connection: Connection, unit: StudyUnit, source: Long, target: Long): DroppedUnits {
            val keys = unit.keyColumns.joinToString(", ") { (column, _) -> column }
            val (sourceWins, targetWins) = connection.prepareStatement(
                "SELECT $keys, max(written_at) FILTER (WHERE visitor_id = ?) > max(written_at) FILTER (WHERE visitor_id = ?) AS source_wins " +
                    "FROM (${unit.rows}) unit_row WHERE visitor_id IN (?, ?) GROUP BY $keys HAVING count(DISTINCT visitor_id) = 2",
            ).use { statement ->
                listOf(source, target, source, target).forEachIndexed { index, visitorId -> statement.setLong(index + 1, visitorId) }
                statement.executeQuery().use { result ->
                    buildList {
                        while (result.next()) add(unit.keyColumns.indices.map { result.getObject(it + 1) } to result.getBoolean("source_wins"))
                    }
                }
            }.partition { (_, wins) -> wins }
            deleteUnits(connection, unit, target, sourceWins.map { it.first })
            deleteUnits(connection, unit, source, targetWins.map { it.first })
            return DroppedUnits(source = targetWins.size, target = sourceWins.size)
        }

        private fun deleteUnits(connection: Connection, unit: StudyUnit, visitorId: Long, unitKeys: List<List<Any>>) {
            if (unitKeys.isEmpty()) return
            val columns = unit.keyColumns.joinToString(", ") { (column, _) -> column }
            val arrays = unit.keyColumns.joinToString(", ") { (_, type) -> "?::$type[]" }
            unit.deletions.forEach { deletion ->
                connection.prepareStatement("DELETE FROM $deletion visitor_id = ? AND ($columns) IN (SELECT * FROM unnest($arrays))").use { statement ->
                    statement.setLong(1, visitorId)
                    unit.keyColumns.forEachIndexed { index, (_, type) ->
                        statement.setArray(index + 2, connection.createArrayOf(type, unitKeys.map { it[index] }.toTypedArray()))
                    }
                    statement.executeUpdate()
                }
            }
        }

        /** 계정 줄을 만들거나 login · 마지막 로그인을 새로 적는다 — 이 문장이 계정 줄을 잠근다(같은 계정의 로그인은 여기서 한 줄로 선다) */
        fun upsertAccount(connection: Connection, login: AccountLogin): AccountRow =
            readAccount(connection, "INSERT INTO account (github_id, github_login, created_at, last_login_at) VALUES (?, ?, ?, ?) ON CONFLICT (github_id) DO UPDATE " +
                "SET github_login = EXCLUDED.github_login, last_login_at = EXCLUDED.last_login_at RETURNING $ACCOUNT_COLUMNS",
                login.githubId, login.githubLogin, timestamp(login.now), timestamp(login.now))!!

        /** 있는 계정 줄에만 login · 마지막 로그인을 적고 잠근다 — 줄이 없으면(그 사이 탈퇴 · 삭제) 만들지 않고 null */
        fun touchAccount(connection: Connection, login: AccountLogin): AccountRow? =
            readAccount(connection, "UPDATE account SET github_login = ?, last_login_at = ? WHERE github_id = ? RETURNING $ACCOUNT_COLUMNS",
                login.githubLogin, timestamp(login.now), login.githubId)

        const val ACCOUNT_COLUMNS = "id, github_id, github_login, status, created_at, status_changed_at, last_login_at"

        val accountRow = RowMapper { row, _ ->
            AccountRow(
                id = row.getLong("id"),
                githubId = row.getLong("github_id"),
                githubLogin = row.getString("github_login"),
                status = AccountStatus.of(row.getString("status"))!!,
                appliedAt = row.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                statusChangedAt = row.getObject("status_changed_at", OffsetDateTime::class.java)?.toInstant(),
                lastLoginAt = row.getObject("last_login_at", OffsetDateTime::class.java).toInstant(),
            )
        }

        /** [ACCOUNT_COLUMNS] 를 돌려주는 문장의 첫 줄 — 없으면 null */
        fun readAccount(connection: Connection, sql: String, vararg values: Any?): AccountRow? = connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { result -> if (result.next()) accountRow.mapRow(result, 0) else null }
        }

        /** 상한이 세는 대기 수 — 허용 목록의 계정은 신청 없이 들어오므로 세지 않는다 */
        fun countPending(connection: Connection, sessions: AccountSessions): Int =
            connection.prepareStatement("SELECT count(*) FROM account WHERE status = 'pending' AND github_id <> ALL (?)").use { statement ->
                statement.setArray(1, connection.createArrayOf("int8", sessions.allowedGithubIds.toTypedArray()))
                statement.executeQuery().use { result -> result.next(); result.getInt(1) }
            }

        /** 이 트랜잭션의 잠금 기다림은 3초 · 문장은 5초에서 끊는다 — 부르는 쪽(로그인 콜백)의 기한을 넘기지 않게 */
        fun limitWaits(connection: Connection) = connection.createStatement().use { statement ->
            statement.execute("SET LOCAL lock_timeout = '3s'")
            statement.execute("SET LOCAL statement_timeout = '5s'")
        }

        fun lockUntilCommit(connection: Connection, lock: Long) = connection.prepareStatement("SELECT pg_advisory_xact_lock(?)").use { statement ->
            statement.setLong(1, lock)
            statement.executeQuery().close()
        }

        /** 계정의 기록 주인과 (있으면) 익명 토큰의 방문자를 번호의 차례로 잠근다 — token_hash 마다의 번호. 기다리는 사이 지워졌거나 계정으로 간 줄은 빠진다 */
        fun lockAccountVisitors(connection: Connection, accountHash: String, anonymousHash: String?): Map<String, Long> =
            connection.prepareStatement(
                "SELECT id, token_hash FROM study_visitor WHERE token_hash = ? OR (token_hash = ? AND account_id IS NULL) ORDER BY id FOR UPDATE",
            ).use { statement ->
                statement.setString(1, accountHash)
                statement.setString(2, anonymousHash)
                statement.executeQuery().use { result -> buildMap { while (result.next()) put(result.getString("token_hash"), result.getLong("id")) } }
            }

        /** 보고 한 줄 — 같은 키가 있으면 아무것도 하지 않는다(처음 줄이 그대로). 넣은 줄의 수 */
        fun insertReport(connection: Connection, visitorId: Long, report: TopicReport): Int =
            insert(connection, "INSERT INTO topic_report (report_id, visitor_id, topic_path, kind, version, content_sha, metrics, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?) ON CONFLICT (visitor_id, topic_path, kind, version) DO NOTHING",
                report.reportId, visitorId, report.topicPath, report.kind.word, report.version, report.contentSha, report.metricsJson, report.createdAt)

        /**
         * 묶음(트랜잭션) 안의 보고 넣기(T6a ①) — savepoint 로 감싼다: PostgreSQL 은 묶음 안의 한 문장이 실패하면 묶음 전체를 aborted 로 두므로,
         * 넣기(와 savepoint 놓기)가 어떤 Exception 으로 실패하든 savepoint 까지 되돌린 뒤 [TopicReportWrite.Failed] — 학습 쓰기는 그대로 커밋된다.
         */
        fun insertReportUnderSavepoint(connection: Connection, visitorId: Long, report: TopicReport): TopicReportWrite {
            // savepoint 를 만들지 못하면 묶음을 이어 쓸 수 없다 — DataAccessException 으로 던져 묶음 전체가 실패한다(설계가 받아들인 경우)
            val savepoint = try {
                connection.setSavepoint()
            } catch (error: SQLException) {
                throw DataAccessResourceFailureException("report savepoint could not be set", error)
            }
            return try {
                val inserted = insertReport(connection, visitorId, report)
                connection.releaseSavepoint(savepoint)
                if (inserted == 1) TopicReportWrite.Saved else TopicReportWrite.Exists
            } catch (error: Exception) {
                // 되돌림마저 실패하면(연결이 끊김) 묶음이 aborted 로 남는다 — 던져 묶음 전체가 실패한다(설계가 받아들인 경우)
                try {
                    connection.rollback(savepoint)
                } catch (rollbackError: SQLException) {
                    throw DataAccessResourceFailureException("report savepoint could not be rolled back", rollbackError)
                }
                TopicReportWrite.Failed(error.javaClass.simpleName)
            }
        }

        /** FK 위반의 SQL 상태 — ②의 넣기에서 방문자가 그 사이 지워졌다 */
        const val FOREIGN_KEY_VIOLATION = "23503"

        val topicReportRow = RowMapper { row, _ ->
            TopicReport(
                reportId = row.getObject("report_id", UUID::class.java),
                topicPath = row.getString("topic_path"),
                kind = TopicReportKind.entries.single { it.word == row.getString("kind") },
                version = row.getString("version"),
                contentSha = row.getString("content_sha"),
                metricsJson = row.getString("metrics"),
                createdAt = row.getObject("created_at", OffsetDateTime::class.java).toInstant(),
            )
        }

        /**
         * 시도를 읽는 길에서 학습 흐름의 확정 전 시도(S3b 고침 1 의 3)와 채점 없는 복습 시도(S4 고침 1 의 3)를 빼는 조건 —
         * 별칭 `a` · `g` · `s` · `r` 의 이음([VISIBILITY_JOIN])과 함께 쓴다. 포기의 줄은 틀림 채점이 함께 들어 늘 보인다
         */
        const val VISIBLE = "((s.attempt_id IS NULL AND r.attempt_id IS NULL) OR g.attempt_id IS NOT NULL)"
        const val VISIBILITY_JOIN = "LEFT JOIN study_attempt s ON s.attempt_id = a.attempt_id LEFT JOIN review_attempt r ON r.attempt_id = a.attempt_id"
        /** 도움을 받은 학습 시도(고침 1 의 16) — 학습 흐름(`round = 'learn'`)에서 힌트를 씀 · 포기 · 둘째 시도. 복습의 시도는 보지 않는다(S4 고침 1 의 7) */
        const val ASSISTED = "(s.attempt_id IS NOT NULL AND s.round = 'learn' AND (s.hints_used > 0 OR s.kind = 'GIVE_UP' OR s.ordinal = 2))"

        /** 예측 · 대조의 표 — 같은 꼴의 묶음([recordStudy])이 둘을 함께 쓴다(이름은 이 코드의 상수만 — 입력이 들지 않는다) */
        enum class StudyTable(val table: String, val idColumn: String) {
            PREDICTION("study_prediction", "prediction_id"), CONTRAST("study_contrast", "contrast_id"),
        }

        /** 그 번호의 줄이 놓인 자리 — 주인(방문자 번호) · 주제 · 절 */
        data class StudyRowPlace(val visitorId: Long, val topicPath: String, val sectionId: String)

        /** 그 번호의 줄이 놓인 자리 — 없으면 null */
        fun studyPlaceOf(connection: Connection, table: StudyTable, id: UUID): StudyRowPlace? =
            connection.prepareStatement("SELECT visitor_id, topic_path, section_id FROM ${table.table} WHERE ${table.idColumn} = ?").use { statement ->
                statement.setObject(1, id)
                statement.executeQuery().use { result ->
                    if (result.next()) StudyRowPlace(result.getLong(1), result.getString(2), result.getString(3)) else null
                }
            }

        /** 이 방문자의 그 주제 예측 · 대조 — 낸 시각의 차례 */
        fun readStudyRecords(connection: Connection, visitorId: Long, topicPath: String): StudyTopicRecords {
            val predictions = connection.prepareStatement(
                "SELECT prediction_id, topic_path, section_id, study_sha, prediction, submitted_at FROM study_prediction " +
                    "WHERE visitor_id = ? AND topic_path = ? ORDER BY submitted_at, prediction_id",
            ).use { statement ->
                statement.setLong(1, visitorId)
                statement.setString(2, topicPath)
                statement.executeQuery().use { result ->
                    buildList {
                        while (result.next()) add(StudyPrediction(
                            result.getObject("prediction_id", UUID::class.java), result.getString("topic_path"), result.getString("section_id"),
                            result.getString("study_sha"), result.getString("prediction"),
                            result.getObject("submitted_at", OffsetDateTime::class.java).toInstant(),
                        ))
                    }
                }
            }
            val contrasts = connection.prepareStatement(
                "SELECT contrast_id, topic_path, section_id, verdict, explanation, submitted_at FROM study_contrast " +
                    "WHERE visitor_id = ? AND topic_path = ? ORDER BY submitted_at, contrast_id",
            ).use { statement ->
                statement.setLong(1, visitorId)
                statement.setString(2, topicPath)
                statement.executeQuery().use { result ->
                    buildList {
                        while (result.next()) add(StudyContrast(
                            result.getObject("contrast_id", UUID::class.java), result.getString("topic_path"), result.getString("section_id"),
                            ContrastVerdict.valueOf(result.getString("verdict")), result.getString("explanation"),
                            result.getObject("submitted_at", OffsetDateTime::class.java).toInstant(),
                        ))
                    }
                }
            }
            val hints = connection.prepareStatement(
                "SELECT hint_id, topic_path, question_number, slot, draft, opened_at FROM study_hint " +
                    "WHERE visitor_id = ? AND topic_path = ? AND round = 'learn' ORDER BY question_number, slot",
            ).use { statement ->
                statement.setLong(1, visitorId)
                statement.setString(2, topicPath)
                statement.executeQuery().use { result ->
                    buildList {
                        while (result.next()) add(StudyHint(
                            result.getObject("hint_id", UUID::class.java), result.getString("topic_path"), result.getInt("question_number"),
                            result.getInt("slot"), result.getString("draft"), result.getObject("opened_at", OffsetDateTime::class.java).toInstant(),
                        ))
                    }
                }
            }
            val attempts = connection.prepareStatement("SELECT $STUDY_ATTEMPT_COLUMNS WHERE a.visitor_id = ? AND a.topic_path = ? AND s.round = 'learn' " +
                "ORDER BY s.submitted_at, s.ordinal, a.attempt_id").use { statement ->
                statement.setLong(1, visitorId)
                statement.setString(2, topicPath)
                statement.executeQuery().use { result -> buildList { while (result.next()) add(studyAttemptOf(result)) } }
            }
            val checks = connection.prepareStatement(
                "SELECT c.attempt_id, c.source, c.element_no, c.present, c.quote, c.created_at FROM study_element_check c " +
                    "JOIN quiz_attempt a ON a.attempt_id = c.attempt_id WHERE a.visitor_id = ? AND a.topic_path = ? ORDER BY c.attempt_id, c.source, c.element_no",
            ).use { statement ->
                statement.setLong(1, visitorId)
                statement.setString(2, topicPath)
                statement.executeQuery().use { result ->
                    buildList {
                        while (result.next()) add(StudyElementCheck(
                            result.getObject("attempt_id", UUID::class.java), ElementCheckSource.entries.single { it.word == result.getString("source") },
                            result.getInt("element_no"), result.getObject("present") as Boolean?, result.getString("quote"),
                            result.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                        ))
                    }
                }
            }
            val connections = connection.prepareStatement(
                "SELECT connection_id, topic_path, slot, text, submitted_at FROM study_connection WHERE visitor_id = ? AND topic_path = ? ORDER BY slot",
            ).use { statement ->
                statement.setLong(1, visitorId)
                statement.setString(2, topicPath)
                statement.executeQuery().use { result ->
                    buildList {
                        while (result.next()) add(StudyConnection(
                            result.getObject("connection_id", UUID::class.java), result.getString("topic_path"), result.getInt("slot"),
                            result.getString("text"), result.getObject("submitted_at", OffsetDateTime::class.java).toInstant(),
                        ))
                    }
                }
            }
            return StudyTopicRecords(predictions, contrasts, hints, attempts, checks, connections)
        }

        /** 학습 시도의 칸 — 학습 시도(`s`) · 그 시도(`a`) · 채점(`g`) */
        const val STUDY_ATTEMPT_COLUMNS = """
            a.attempt_id, a.topic_path, a.question_number, a.answer, s.kind, s.ordinal, s.hints_used, s.study_sha, s.element_count, s.submitted_at,
            g.grade, g.graded_at
            FROM study_attempt s JOIN quiz_attempt a ON a.attempt_id = s.attempt_id LEFT JOIN quiz_grade g ON g.attempt_id = s.attempt_id"""

        fun studyAttemptOf(result: java.sql.ResultSet) = StudyAttemptRecord(
            attemptId = result.getObject("attempt_id", UUID::class.java),
            topicPath = result.getString("topic_path"),
            questionNumber = result.getInt("question_number"),
            answer = result.getString("answer"),
            kind = StudyAttemptKind.valueOf(result.getString("kind")),
            ordinal = result.getInt("ordinal"),
            hintsUsed = result.getInt("hints_used"),
            studySha = result.getString("study_sha"),
            elementCount = (result.getObject("element_count") as Number?)?.toInt(),
            submittedAt = result.getObject("submitted_at", OffsetDateTime::class.java).toInstant(),
            grade = result.getString("grade")?.let(Grade::valueOf),
            gradedAt = result.getObject("graded_at", OffsetDateTime::class.java)?.toInstant(),
        )

        /**
         * 이 방문자의 복습 기록(S4) — 그날([dayStart, dayEnd))에 낸 복습 시도와 아직 채점이 없는 복습 시도(낸 시각의 차례) · 그 시도들의 요소 확인 ·
         * 질문마다 채점된 복습 시도의 수. 방문자 조건은 quiz_attempt 의 색인으로 찾는다
         */
        fun readReviewRecords(connection: Connection, visitorId: Long, dayStart: Instant, dayEnd: Instant): ReviewRecords {
            val attempts = connection.prepareStatement(
                "SELECT a.attempt_id, a.topic_path, a.question_number, a.question_hash, a.answer, a.content_sha, r.variant, r.submitted_at, r.give_up_id, " +
                    "g.grade, g.graded_at, s.attempt_id IS NOT NULL AS staged, s.element_count FROM review_attempt r " +
                    "JOIN quiz_attempt a ON a.attempt_id = r.attempt_id LEFT JOIN quiz_grade g ON g.attempt_id = r.attempt_id " +
                    "LEFT JOIN study_attempt s ON s.attempt_id = r.attempt_id " +
                    "WHERE a.visitor_id = ? AND ((r.submitted_at >= ? AND r.submitted_at < ?) OR g.attempt_id IS NULL OR (g.graded_at >= ? AND g.graded_at < ?)) " +
                    "ORDER BY r.submitted_at, a.attempt_id",
            ).use { statement ->
                statement.setLong(1, visitorId)
                statement.setObject(2, timestamp(dayStart))
                statement.setObject(3, timestamp(dayEnd))
                statement.setObject(4, timestamp(dayStart))
                statement.setObject(5, timestamp(dayEnd))
                statement.executeQuery().use { result ->
                    buildList {
                        while (result.next()) add(ReviewAttemptRecord(
                            attemptId = result.getObject("attempt_id", UUID::class.java),
                            topicPath = result.getString("topic_path"),
                            questionNumber = result.getInt("question_number"),
                            questionHash = result.getString("question_hash"),
                            answer = result.getString("answer"),
                            contentSha = result.getString("content_sha"),
                            variant = (result.getObject("variant") as Number?)?.toInt(),
                            submittedAt = result.getObject("submitted_at", OffsetDateTime::class.java).toInstant(),
                            grade = result.getString("grade")?.let(Grade::valueOf),
                            gradedAt = result.getObject("graded_at", OffsetDateTime::class.java)?.toInstant(),
                            staged = result.getBoolean("staged"),
                            elementCount = (result.getObject("element_count") as Number?)?.toInt(),
                            giveUpId = result.getObject("give_up_id", UUID::class.java),
                        ))
                    }
                }
            }
            val checks = if (attempts.isEmpty()) emptyList() else connection.prepareStatement(
                "SELECT attempt_id, source, element_no, present, quote, created_at FROM study_element_check WHERE attempt_id = ANY(?) " +
                    "ORDER BY attempt_id, source, element_no",
            ).use { statement ->
                statement.setArray(1, connection.createArrayOf("uuid", attempts.map { it.attemptId }.toTypedArray()))
                statement.executeQuery().use { result ->
                    buildList {
                        while (result.next()) add(StudyElementCheck(
                            result.getObject("attempt_id", UUID::class.java), ElementCheckSource.entries.single { it.word == result.getString("source") },
                            result.getInt("element_no"), result.getObject("present") as Boolean?, result.getString("quote"),
                            result.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                        ))
                    }
                }
            }
            val gradedCounts = connection.prepareStatement(
                "SELECT a.topic_path, a.question_number, a.question_hash, count(*) AS graded FROM review_attempt r " +
                    "JOIN quiz_attempt a ON a.attempt_id = r.attempt_id JOIN quiz_grade g ON g.attempt_id = r.attempt_id " +
                    "WHERE a.visitor_id = ? GROUP BY a.topic_path, a.question_number, a.question_hash",
            ).use { statement ->
                statement.setLong(1, visitorId)
                statement.executeQuery().use { result ->
                    buildMap {
                        while (result.next()) put(ReviewQuestionKey(result.getString("topic_path"), result.getInt("question_number"),
                            result.getString("question_hash")), result.getInt("graded"))
                    }
                }
            }
            return ReviewRecords(attempts, checks, gradedCounts)
        }

        /** 그 번호의 줄의 주인(없으면 null) — [sql] 의 칸: 방문자 · 주제 · 질문 번호(없으면 NULL) · 학습 흐름인가 · (있으면) 복습의 시도인가 */
        fun ownerOf(connection: Connection, sql: String, id: UUID): StudyRowOwner? =
            connection.prepareStatement(sql).use { statement ->
                statement.setObject(1, id)
                statement.executeQuery().use { result ->
                    if (!result.next()) null
                    else StudyRowOwner(result.getLong(1), result.getString(2), (result.getObject(3) as Number?)?.toInt(), result.getBoolean(4),
                        result.metaData.columnCount >= 5 && result.getBoolean(5))
                }
            }

        /** 하루 상한의 수 — 방문자 · [dayStart, dayEnd) 의 자리 둘 · 셋(이름은 이 코드의 상수만) */
        val DAILY_COUNTS = mapOf(
            StudyDailyCount.HINTS to "SELECT count(*) FROM study_hint WHERE visitor_id = ? AND opened_at >= ? AND opened_at < ?",
            StudyDailyCount.ATTEMPTS to "SELECT count(*) FROM quiz_attempt WHERE visitor_id = ? AND submitted_at >= ? AND submitted_at < ?",
            // 그날 확정한 학습 시도 = 그날 채점이 붙은 답의 학습 시도(포기는 확정이 아니다)
            StudyDailyCount.CONFIRMATIONS to "SELECT count(*) FROM quiz_grade g JOIN study_attempt s ON s.attempt_id = g.attempt_id " +
                "JOIN quiz_attempt a ON a.attempt_id = g.attempt_id WHERE a.visitor_id = ? AND s.kind = 'ANSWER' AND g.graded_at >= ? AND g.graded_at < ?",
            StudyDailyCount.CONNECTIONS to "SELECT count(*) FROM study_connection WHERE visitor_id = ? AND submitted_at >= ? AND submitted_at < ?",
        )

        /** 넣기 하나(한 줄) — 자리 값을 차례로 */
        fun insert(connection: Connection, sql: String, vararg values: Any?): Int = write(connection, sql, *values)

        /** 쓰는 문장 하나 — 자리 값을 차례로. 닿은 줄의 수 */
        fun write(connection: Connection, sql: String, vararg values: Any?): Int =
            connection.prepareStatement(sql).use { statement ->
                values.forEachIndexed { index, value -> statement.setObject(index + 1, if (value is Instant) timestamp(value) else value) }
                statement.executeUpdate()
            }

        /** 예측 한 줄을 넣는다 — 같은 번호 · 같은 (방문자, 주제, 절)이 있으면 아무것도 하지 않는다. 넣은 줄의 수 */
        fun insertPrediction(connection: Connection, visitorId: Long, prediction: StudyPrediction): Int =
            connection.prepareStatement(
                "INSERT INTO study_prediction (prediction_id, visitor_id, topic_path, section_id, study_sha, prediction, submitted_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
            ).use { statement ->
                statement.setObject(1, prediction.predictionId)
                statement.setLong(2, visitorId)
                statement.setString(3, prediction.topicPath)
                statement.setString(4, prediction.sectionId)
                statement.setString(5, prediction.studySha)
                statement.setString(6, prediction.text)
                statement.setObject(7, timestamp(prediction.submittedAt))
                statement.executeUpdate()
            }

        /** 대조 한 줄을 넣는다 — [insertPrediction] 과 같은 규칙 */
        fun insertContrast(connection: Connection, visitorId: Long, contrast: StudyContrast): Int =
            connection.prepareStatement(
                "INSERT INTO study_contrast (contrast_id, visitor_id, topic_path, section_id, verdict, explanation, submitted_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
            ).use { statement ->
                statement.setObject(1, contrast.contrastId)
                statement.setLong(2, visitorId)
                statement.setString(3, contrast.topicPath)
                statement.setString(4, contrast.sectionId)
                statement.setString(5, contrast.verdict.name)
                statement.setString(6, contrast.explanation)
                statement.setObject(7, timestamp(contrast.submittedAt))
                statement.executeUpdate()
            }

        /** 방문자 줄을 잠근다(FOR UPDATE — 같은 방문자의 쓰기가 여기서 한 줄로 선다). 줄이 없으면(그 사이 지워짐) DataAccessException */
        fun lockVisitor(connection: Connection, visitorId: Long, what: String) {
            val locked = connection.prepareStatement("SELECT id FROM study_visitor WHERE id = ? FOR UPDATE").use { statement ->
                statement.setLong(1, visitorId)
                statement.executeQuery().use { result -> result.next() }
            }
            if (!locked) throw EmptyResultDataAccessException("study visitor gone before the $what", 1)
        }

        const val INSERT_OPINION = """
            INSERT INTO quiz_opinion (attempt_id, opinion, suggested_grade, source, created_at)
            VALUES (?, ?, ?, ?, ?) ON CONFLICT (attempt_id) DO NOTHING"""

        const val OPINIONS = "SELECT attempt_id, opinion, suggested_grade, source, created_at FROM quiz_opinion WHERE attempt_id = ANY(?)"

        val opinionRow = RowMapper { row, _ ->
            QuizOpinion(
                attemptId = row.getObject("attempt_id", UUID::class.java),
                text = row.getString("opinion"),
                suggestedGrade = row.getString("suggested_grade")?.let(Grade::valueOf),
                source = OpinionSource.entries.single { it.word == row.getString("source") },
                createdAt = row.getObject("created_at", OffsetDateTime::class.java).toInstant(),
            )
        }

        /** 주제마다 가장 나중의 표시(mark_id 의 차례) 가운데 "읽음"인 것 — 방문자 조건은 색인 (visitor_id, topic_path) 로 찾는다 */
        const val READING_MARKS = """
            SELECT topic_path, marked_at FROM (
                SELECT DISTINCT ON (topic_path) topic_path, is_read, marked_at
                FROM reading_mark WHERE visitor_id = ?
                ORDER BY topic_path, mark_id DESC
            ) latest
            WHERE is_read
            ORDER BY topic_path"""

        val readingMarkRow = RowMapper { row, _ -> ReadingMark(row.getString("topic_path"), row.getObject("marked_at", OffsetDateTime::class.java).toInstant()) }

        const val INSERT_READING_MARK = "INSERT INTO reading_mark (visitor_id, topic_path, is_read, marked_at) VALUES (?, ?, ?, ?) RETURNING marked_at"

        /** 표시 한 줄을 넣고 저장된 시각을 돌려준다(DB 의 정밀도 — 뒤에 읽는 값과 같다) */
        fun insertReadingMark(connection: Connection, visitorId: Long, topicPath: String, read: Boolean, markedAt: Instant): Instant =
            connection.prepareStatement(INSERT_READING_MARK).use { statement ->
                statement.setLong(1, visitorId)
                statement.setString(2, topicPath)
                statement.setBoolean(3, read)
                statement.setObject(4, timestamp(markedAt))
                statement.executeQuery().use { result -> result.next(); result.getObject(1, OffsetDateTime::class.java).toInstant() }
            }

        /**
         * 방문자 줄을 지우고 그 시도의 수를 낸다 — 자리: 번호 · 계정의 기록 주인인가. 지운 줄이 없으면 결과도 없다(시도가 0 인 방문자를 지운 것과 가른다).
         * 기다리는 사이 로그인이 그 줄을 계정의 기록 주인으로 바꿨으면 둘째 자리가 맞지 않아 지우지 않는다
         */
        const val DELETE_VISITOR = """
            WITH removed AS (DELETE FROM study_visitor WHERE id = ? AND (account_id IS NOT NULL) = ? RETURNING id)
            SELECT (SELECT count(*) FROM quiz_attempt WHERE visitor_id = removed.id) FROM removed"""

        const val INSERT_VISITOR = "INSERT INTO study_visitor (token_hash, last_visit_on, created_at) VALUES (?, ?, ?) RETURNING id"

        /** 방문자 줄을 넣고 그 id 를 돌려준다(트랜잭션 안에서 — 첫 답 · 첫 읽음) */
        fun insertVisitor(connection: Connection, tokenHash: String, today: LocalDate, createdAt: Instant): Long =
            connection.prepareStatement(INSERT_VISITOR).use { statement ->
                statement.setString(1, tokenHash)
                statement.setObject(2, today)
                statement.setObject(3, timestamp(createdAt))
                statement.executeQuery().use { result -> result.next(); result.getLong(1) }
            }

        /** 상태 계산용 — 답 본문 칸을 읽지 않는다(명세 16) */
        const val SUMMARY_COLUMNS = """
            a.attempt_id, a.topic_path, a.question_number, a.content_sha, a.question_hash, a.submitted_at, g.grade, g.graded_at, $ASSISTED AS assisted
            FROM quiz_attempt a LEFT JOIN quiz_grade g ON g.attempt_id = a.attempt_id $VISIBILITY_JOIN"""

        val summaryRow = RowMapper { row, _ ->
            AttemptSummary(
                attemptId = row.getObject("attempt_id", UUID::class.java),
                topicPath = row.getString("topic_path"),
                questionNumber = row.getInt("question_number"),
                contentSha = row.getString("content_sha"),
                questionHash = row.getString("question_hash"),
                submittedAt = row.getObject("submitted_at", OffsetDateTime::class.java).toInstant(),
                grade = row.getString("grade")?.let(Grade::valueOf),
                gradedAt = row.getObject("graded_at", OffsetDateTime::class.java)?.toInstant(),
                assisted = row.getBoolean("assisted"),
            )
        }

        const val QUESTION_ATTEMPTS = """
            SELECT a.topic_path, a.question_number, a.question_hash, count(*) AS attempts, max(a.submitted_at) AS last_submitted_at,
                   (array_agg(g.grade ORDER BY a.submitted_at DESC, a.attempt_id DESC) FILTER (WHERE g.grade IS NOT NULL))[1] AS last_grade,
                   max(a.submitted_at) FILTER (WHERE g.grade IS NOT NULL) AS last_graded_submitted_at
            FROM quiz_attempt a LEFT JOIN quiz_grade g ON g.attempt_id = a.attempt_id $VISIBILITY_JOIN
            WHERE a.visitor_id = ? AND $VISIBLE
            GROUP BY a.topic_path, a.question_number, a.question_hash
            ORDER BY a.topic_path, a.question_number, a.question_hash
            LIMIT ?"""

        val questionAttemptsRow = RowMapper { row, _ ->
            QuestionAttempts(
                topicPath = row.getString("topic_path"),
                questionNumber = row.getInt("question_number"),
                questionHash = row.getString("question_hash"),
                attempts = row.getInt("attempts"),
                lastGrade = row.getString("last_grade")?.let(Grade::valueOf),
                lastSubmittedAt = row.getObject("last_submitted_at", OffsetDateTime::class.java).toInstant(),
            )
        }

        val gradedQuestionAttemptsRow = RowMapper { row, number ->
            GradedQuestionAttempts(questionAttemptsRow.mapRow(row, number), row.getObject("last_graded_submitted_at", OffsetDateTime::class.java)?.toInstant())
        }

        /**
         * 낸 시도를 (한국 날짜, 주제)마다 접어 센다 — 날짜는 `AT TIME ZONE 'Asia/Seoul'`(ReviewSchedule.ZONE 과 같은 곳 — DB 세션의 시간대에 기대지 않는다).
         * 기간은 낸 시각의 범위로 걸어 색인 (visitor_id, submitted_at) 으로 찾는다
         */
        const val TOPIC_DAY_ATTEMPTS = """
            SELECT (a.submitted_at AT TIME ZONE 'Asia/Seoul')::date AS day, a.topic_path,
                   count(*) AS answered, count(*) FILTER (WHERE g.grade = 'CORRECT') AS correct
            FROM quiz_attempt a LEFT JOIN quiz_grade g ON g.attempt_id = a.attempt_id $VISIBILITY_JOIN
            WHERE a.visitor_id = ? AND a.submitted_at >= ? AND a.submitted_at < ? AND $VISIBLE
            GROUP BY day, a.topic_path
            ORDER BY day DESC, a.topic_path"""

        val topicDayAttemptsRow = RowMapper { row, _ ->
            TopicDayAttempts(
                day = row.getObject("day", LocalDate::class.java),
                topicPath = row.getString("topic_path"),
                answered = row.getInt("answered"),
                correct = row.getInt("correct"),
            )
        }

        const val ATTEMPT_COLUMNS = """
            a.attempt_id, a.topic_path, a.question_number, a.answer, a.content_sha, a.question_hash, a.submitted_at, g.grade, g.graded_at
            FROM quiz_attempt a LEFT JOIN quiz_grade g ON g.attempt_id = a.attempt_id $VISIBILITY_JOIN"""

        val attemptRow = RowMapper { row, _ ->
            StoredAttempt(
                attemptId = row.getObject("attempt_id", UUID::class.java),
                topicPath = row.getString("topic_path"),
                questionNumber = row.getInt("question_number"),
                answer = row.getString("answer"),
                contentSha = row.getString("content_sha"),
                questionHash = row.getString("question_hash"),
                submittedAt = row.getObject("submitted_at", OffsetDateTime::class.java).toInstant(),
                grade = row.getString("grade")?.let(Grade::valueOf),
                gradedAt = row.getObject("graded_at", OffsetDateTime::class.java)?.toInstant(),
            )
        }

        val visitorRow = RowMapper { row, _ -> Visitor(row.getLong("id"), row.getObject("last_visit_on", LocalDate::class.java)) }

        fun timestamp(instant: Instant): OffsetDateTime = instant.atOffset(ZoneOffset.UTC)

        /**
         * DB 에 닿지 못한 것인가 — 풀의 대기 초과 예외를 원인 사슬의 칸으로 가른다(메시지 글자는 읽지 않는다).
         * 보는 칸: 사슬 안 SQLException 의 SQL 상태 부류 `08`(SQL 표준의 "연결 예외" — pgjdbc 의 연결 거부 08001 · 끊긴 연결 08003 · 08006),
         * 그리고 `ConnectException` · `UnknownHostException`. 하나라도 있으면 쉼을 건다.
         * HikariCP(7.0.2)는 대기 초과 예외에 풀이 마지막으로 겪은 연결 실패를 원인으로 달고 그 SQL 상태를 옮겨 싣는다. 그 칸에는
         * 새 연결 만들기의 실패만이 아니라 풀에서 꺼낸 연결의 검증 실패(DB 가 멈춘 순간의 08003 등)도 남고, 새 연결 만들기가
         * 성공해야 지워진다.
         * 걸리지 않는 경우(쉼 없이 요청마다 풀 대기 2초를 치른다): 풀 바닥(연결이 모두 쓰이는 중 — 앞선 실패가 지워져 있으면 원인도
         * SQL 상태도 없다) · 패킷을 버리는 주소(대기 시간 안에 연결 실패가 나지 않아 원인이 비어 있다) · 틀린 비밀번호 28P01 ·
         * 없는 데이터베이스 3D000 · 기동 중 57P03(부류가 08 이 아니다).
         * 남는 틈: 연결 실패 직후 새 연결 만들기가 풀 대기 시간보다 오래 걸리는 동안에는 앞선 실패가 칸에 남아 있어, 그동안의
         * 풀 바닥 대기 초과도 닿지 못함으로 읽혀 쉼이 걸릴 수 있다.
         */
        fun couldNotConnect(error: Throwable): Boolean =
            generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.take(16).any { cause ->
                (cause is SQLException && cause.sqlState?.startsWith("08") == true) ||
                    cause is java.net.ConnectException || cause is java.net.UnknownHostException
            }

        const val INSERT_ATTEMPT = """
            INSERT INTO quiz_attempt (attempt_id, visitor_id, topic_path, question_number, answer, content_sha, question_hash, submitted_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (attempt_id) DO NOTHING"""

        /** 시도 한 줄을 넣는다(같은 번호면 아무것도 하지 않는다) */
        fun insertAttempt(connection: Connection, visitorId: Long, submission: AnswerSubmission, submittedAt: Instant) {
            connection.prepareStatement(INSERT_ATTEMPT.trimIndent()).use { statement ->
                statement.setObject(1, submission.attemptId)
                statement.setLong(2, visitorId)
                statement.setString(3, submission.topicPath)
                statement.setInt(4, submission.questionNumber)
                statement.setString(5, submission.answer)
                statement.setString(6, submission.contentSha)
                statement.setString(7, submission.questionHash)
                statement.setObject(8, timestamp(submittedAt))
                statement.executeUpdate()
            }
        }

        /** 그 번호의 시도가 이미 있나 — 누구의 것이든 */
        fun attemptExists(connection: Connection, attemptId: UUID): Boolean =
            connection.prepareStatement("SELECT EXISTS (SELECT 1 FROM quiz_attempt WHERE attempt_id = ?)").use { statement ->
                statement.setObject(1, attemptId)
                statement.executeQuery().use { result -> result.next(); result.getBoolean(1) }
            }

        /** 그 방문자의 그 시도(채점 포함) — 없거나 남의 것이면 null */
        fun readAttempt(connection: Connection, visitorId: Long, attemptId: UUID): StoredAttempt? =
            connection.prepareStatement("SELECT $ATTEMPT_COLUMNS WHERE a.attempt_id = ? AND a.visitor_id = ?").use { statement ->
                statement.setObject(1, attemptId)
                statement.setLong(2, visitorId)
                statement.executeQuery().use { result -> if (result.next()) attemptRow.mapRow(result, 0) else null }
            }
    }

    private val writtenTotals = WrittenTotals()
    @Volatile private var schemaReady = false
    /** DB 에 닿지 못한([couldNotConnect]) 때의 [nanoTime] — 그때부터 [unavailablePause] 동안은 DB 에 닿아 보지 않는다. null 이면 쉬지 않는다 */
    @Volatile private var pausedAtNanos: Long? = null

    /**
     * DB 에 닿는 모든 일의 입구 — 쉼 동안이면 곧바로 실패하고(쉼을 늘리지 않는다), DB 에 닿지 못했으면([couldNotConnect]) 쉼을 건다.
     * 쉼은 [couldNotConnect] 에만 건다 — 풀 바닥에 걸면 DB 가 멀쩡해도 바쁜 순간마다 모든 기록 요청이 쉼 동안 실패하고(실측),
     * 키 충돌 같은 SQL 오류에 걸면 잘못된 요청 하나가 모든 기록 요청을 막는다.
     */
    private fun <T> guarded(work: () -> T): T {
        pausedAtNanos?.let { pausedAt ->
            if (nanoTime() - pausedAt < unavailablePause.toNanos()) {
                throw DataAccessResourceFailureException("study db unreachable recently — not retrying yet")
            }
        }
        try {
            return work()
        } catch (error: CannotGetJdbcConnectionException) {
            if (couldNotConnect(error)) pausedAtNanos = nanoTime()
            throw error
        }
    }

    /**
     * 표가 있는 것을 확인한 뒤 [work] 를 돈다 — 아직이면 여기서 만든다(실패는 DataAccessException 그대로).
     * 잠금을 쥐지 않는다: 잠금을 쥔 채 풀을 기다리면 가상 스레드의 실행 자리를 붙잡아 무관한 요청이 밀린다(실측 5.7초).
     * 여러 호출이 함께 만들어도 DB 의 advisory lock 이 줄 세우고 `IF NOT EXISTS` 라 결과는 같다.
     */
    private fun <T> reach(work: (JdbcTemplate) -> T): T = guarded {
        if (!schemaReady) createTables()
        work(jdbc)
    }

    /** 한 트랜잭션 안에서 [work] 를 돈다 — 예외면 되돌린다. [work] 가 스스로 되돌린 뒤의 commit 은 아무것도 남기지 않는다 */
    @Suppress("UNCHECKED_CAST")   // execute 는 T? 를 돌려준다 — T 가 null 을 허용하는 형(첫 시도의 없음)이면 null 도 그대로 돌려준다
    private fun <T> inTransaction(target: JdbcTemplate, work: (Connection) -> T): T =
        target.execute(ConnectionCallback { connection ->
            val autoCommit = connection.autoCommit
            connection.autoCommit = false
            try {
                work(connection).also { connection.commit() }
            } catch (error: Throwable) {
                runCatching { connection.rollback() }
                throw error
            } finally {
                connection.autoCommit = autoCommit
            }
        }) as T

    /** 한 트랜잭션 안에서 [lock] 을 잡고 [work] 를 돈다 — 잠금은 트랜잭션이 끝나면 풀린다 */
    private fun <T> underLock(target: JdbcTemplate, lock: Long, work: (Connection) -> T): T =
        inTransaction(target) { connection ->
            lockUntilCommit(connection, lock)
            work(connection)
        }

    private fun createTables() {
        underLock(jdbc, SCHEMA_LOCK) { connection ->
            connection.createStatement().use { statement ->
                fun holds(condition: String) = statement.executeQuery(condition).use { result -> result.next(); result.getBoolean(1) }
                // 계정 표를 맨 먼저 잠근다 — 계정 줄부터 잠그는 합치기 · 지우기와 같은 차례여야 서로 기다리지 않는다
                if (holds(LACKS_STATUS_COLUMNS)) ADD_STATUS_COLUMNS.forEach { statement.execute(it) }
                if (holds(LACKS_GIT_RECORD)) LOCK_ACCOUNT_FIRST.forEach { statement.execute(it) }
                SCHEMA.forEach { statement.execute(it.trimIndent()) }
            }
        }
        writtenTotals.forgetAll()
        schemaReady = true
    }

    override fun createSchema() = guarded { createTables() }

    override fun findVisitor(tokenHash: String): Visitor? =
        reach { database -> database.query("SELECT id, last_visit_on FROM study_visitor WHERE token_hash = ? AND account_id IS NULL", visitorRow, tokenHash).singleOrNull() }

    /** 세션과 기록 주인의 계정이 같은지 SQL 이 함께 본다 */
    override fun findSessionVisitor(tokenHash: String, now: Instant): SessionVisitor? =
        reach { database -> database.query(
            """
            SELECT v.id, v.last_visit_on, a.id AS account_id, a.github_id, a.github_login, a.status, s.expires_at
            FROM account_session s
            JOIN account a       ON a.id = s.account_id
            JOIN study_visitor v ON v.id = s.visitor_id AND v.account_id = s.account_id
            WHERE s.token_hash = ? AND s.expires_at > ?
            """.trimIndent(),
            { row, number -> SessionVisitor(visitorRow.mapRow(row, number), row.getLong("account_id"), row.getLong("github_id"), row.getString("github_login"),
                row.getObject("expires_at", OffsetDateTime::class.java).toInstant(), AccountStatus.of(row.getString("status"))!!) },
            tokenHash, timestamp(now)).singleOrNull() }

    override fun extendSession(tokenHash: String, expiresAt: Instant, onlyIfBefore: Instant): Int =
        reach { database -> database.update("UPDATE account_session SET expires_at = ? WHERE token_hash = ? AND expires_at < ?",
            timestamp(expiresAt), tokenHash, timestamp(onlyIfBefore)) }

    override fun deleteSession(tokenHash: String): Boolean =
        reach { database -> database.update("DELETE FROM account_session WHERE token_hash = ?", tokenHash) > 0 }

    override fun deleteExpiredSessions(now: Instant): Int =
        reach { database -> database.update("DELETE FROM account_session WHERE expires_at < ?", timestamp(now)) }

    /**
     * 잠금의 차례: 계정 줄 → 방문자 줄(번호 차례) → 겹친 주제의 학습 시도 줄(번호 차례). 기다림은 3초 · 문장은 5초에서 끊는다 — 부르는 쪽의 기한을 넘기지 않게.
     * 계정의 기록 주인이 없으면 브라우저의 방문자 줄이 그대로 기록 주인이 되고(옛 익명 토큰은 더는 닿지 않는다), 있으면 줄을 옮긴 뒤 브라우저의 방문자 줄을 지운다.
     * 허용은 계정 줄을 잠근 뒤에 본다 — 먼저 커밋한 정지 · 지우기는 여기서 보이고, 뒤에 온 것은 이 합치기의 끝을 기다려 방금 만든 세션까지 지운다
     */
    override fun mergeIntoAccount(login: AccountLogin, sessions: AccountSessions): AccountMergeResult? =
        reach { database ->
            inTransaction(database) { connection ->
                limitWaits(connection)
                val account = if (sessions.allowedByConfiguration(login.githubId)) upsertAccount(connection, login) else touchAccount(connection, login)
                if (account == null || !sessions.permits(login.githubId, account.status)) {
                    connection.rollback()
                    return@inTransaction null
                }
                val accountId = account.id
                mergeHook(AccountTransactionStage.AFTER_FIRST_LOCK)
                val accountHash = accountTokenHash(accountId)
                val locked = lockAccountVisitors(connection, accountHash, login.anonymousTokenHash)
                mergeHook(AccountTransactionStage.AFTER_VISITORS_LOCKED)
                val source = login.anonymousTokenHash?.let(locked::get)
                val target = locked[accountHash]
                val result = when {
                    target != null && source != null -> moveRecords(connection, source, target)
                    target != null -> AccountMergeResult(target, adopted = false, emptyMap(), emptyMap())
                    source != null -> {
                        write(connection, "UPDATE study_visitor SET account_id = ?, token_hash = ? WHERE id = ?", accountId, accountHash, source)
                        AccountMergeResult(source, adopted = true, emptyMap(), emptyMap())
                    }
                    else -> {
                        val created = insertVisitor(connection, accountHash, login.today, login.now)
                        write(connection, "UPDATE study_visitor SET account_id = ? WHERE id = ?", accountId, created)
                        AccountMergeResult(created, adopted = false, emptyMap(), emptyMap())
                    }
                }
                write(connection, "UPDATE study_visitor SET last_visit_on = ? WHERE id = ?", login.today, result.visitorId)
                login.previousSessionHash?.let { write(connection, "DELETE FROM account_session WHERE token_hash = ?", it) }
                insert(connection, "INSERT INTO account_session (token_hash, account_id, visitor_id, created_at, expires_at) VALUES (?, ?, ?, ?, ?)",
                    login.sessionHash, accountId, result.visitorId, login.now, login.sessionExpiresAt)
                mergeHook(AccountTransactionStage.BEFORE_COMMIT)
                result
            }
        }

    /** 두 쪽이 다 있을 때 — 겹친 단위의 오래된 쪽을 지우고, 남은 줄의 주인을 [target] 으로 바꾸고, 빈 [source] 를 지운다 */
    private fun moveRecords(connection: Connection, source: Long, target: Long): AccountMergeResult {
        lockOverlappingAttempts(connection, source, target)
        mergeHook(AccountTransactionStage.AFTER_ATTEMPTS_LOCKED)
        val dropped = StudyUnit.entries.associate { unit -> unit.word to dropOlderUnits(connection, unit, source, target) }
        val moved = RECORD_TABLES.associateWith { table -> write(connection, "UPDATE $table SET visitor_id = ? WHERE visitor_id = ?", target, source) }
        write(connection, "DELETE FROM study_visitor WHERE id = ?", source)
        writtenTotals.forget(target)
        return AccountMergeResult(target, adopted = false, moved, dropped)
    }

    override fun deleteAccountRecords(accountId: Long): Int =
        reach { database ->
            inTransaction(database) { connection ->
                connection.prepareStatement("SELECT id FROM account WHERE id = ? FOR UPDATE").use { statement ->
                    statement.setLong(1, accountId)
                    statement.executeQuery().close()
                }
                deleteHook(AccountTransactionStage.AFTER_FIRST_LOCK)
                val visitorId = lockAccountVisitors(connection, accountTokenHash(accountId), null).values.singleOrNull() ?: return@inTransaction 0
                connection.prepareStatement(DELETE_VISITOR.trimIndent()).use { statement ->
                    statement.setLong(1, visitorId)
                    statement.setBoolean(2, true)
                    statement.executeQuery().use { result -> result.next(); result.getInt(1) }
                }
            }
        }

    /**
     * 있는 줄은 상한의 잠금 없이 끝난다 — 잠금은 새로 넣으려는 쪽만 기다리고, 기다린 뒤 다시 본다(같은 사람이 먼저 넣었을 수 있다).
     * 줄은 잠그지 않고 읽는다 — 잠그면 겹친 탈퇴 · 삭제의 끝을 기다렸다가 방금 지운 계정을 새 신청으로 되살린다. 그 사이의 바뀜은 합치기가 잠근 뒤에 본다
     */
    override fun applyForAccount(githubId: Long, githubLogin: String?, now: Instant, pendingLimit: Int, sessions: AccountSessions): AccountApplication =
        reach { database ->
            inTransaction(database) { connection ->
                limitWaits(connection)
                fun known(): AccountApplication? {
                    val account = readAccount(connection, "SELECT $ACCOUNT_COLUMNS FROM account WHERE github_id = ?", githubId) ?: return null
                    if (account.status != AccountStatus.PENDING) return AccountApplication.Known(account.status)
                    val written = write(connection, "UPDATE account SET github_login = COALESCE(?, github_login) WHERE id = ? AND status = 'pending'", githubLogin, account.id)
                    if (written > 0) return AccountApplication.Known(AccountStatus.PENDING)
                    // 줄을 기다리는 사이 상태가 바뀌었거나 지워졌다
                    return readAccount(connection, "SELECT $ACCOUNT_COLUMNS FROM account WHERE id = ?", account.id)?.let { AccountApplication.Known(it.status) } ?: AccountApplication.Removed
                }
                known()?.let { return@inTransaction it }
                if (pendingLimit <= 0) return@inTransaction AccountApplication.NotReceived
                lockUntilCommit(connection, APPLICATION_LOCK)
                known()?.let { return@inTransaction it }
                val pending = countPending(connection, sessions)
                if (pending >= pendingLimit) return@inTransaction AccountApplication.NotReceived
                insert(connection, "INSERT INTO account (github_id, github_login, created_at, last_login_at, status) VALUES (?, ?, ?, ?, 'pending')",
                    githubId, githubLogin, timestamp(now), timestamp(now))
                AccountApplication.Received(pending + 1)
            }
        }

    private fun lockAccount(connection: Connection, accountId: Long): AccountRow? =
        readAccount(connection, "SELECT $ACCOUNT_COLUMNS FROM account WHERE id = ? FOR UPDATE", accountId)

    /** 잠근 계정의 기록 → 세션 → 계정 줄을 지운다 — 탈퇴와 어드민의 삭제가 함께 쓴다 */
    private fun removeAccount(connection: Connection, accountId: Long) {
        deleteHook(AccountTransactionStage.AFTER_FIRST_LOCK)
        lockAccountVisitors(connection, accountTokenHash(accountId), null).values.forEach { write(connection, "DELETE FROM study_visitor WHERE id = ?", it) }
        write(connection, "DELETE FROM account_session WHERE account_id = ?", accountId)
        write(connection, "DELETE FROM account WHERE id = ?", accountId)
        deleteHook(AccountTransactionStage.BEFORE_COMMIT)
    }

    /** 계정 줄을 잠근 뒤 세션을 다시 본다 — 요청을 확인한 뒤 정지됐으면 세션이 없어 지우지 않는다(정지된 줄이 사라져 다시 신청되지 않게) */
    override fun withdrawAccount(accountId: Long, sessionHash: String): Boolean =
        reach { database ->
            inTransaction(database) { connection ->
                lockAccount(connection, accountId) ?: return@inTransaction false
                val listening = connection.prepareStatement("SELECT 1 FROM account_session WHERE token_hash = ? AND account_id = ?").use { statement ->
                    statement.setString(1, sessionHash)
                    statement.setLong(2, accountId)
                    statement.executeQuery().use { it.next() }
                }
                if (listening) removeAccount(connection, accountId)
                listening
            }
        }

    override fun listAccounts(limit: Int, sessions: AccountSessions): AccountListing =
        reach { database ->
            val accounts = database.query(
                "SELECT $ACCOUNT_COLUMNS FROM account ORDER BY (status = 'pending') DESC, CASE WHEN status = 'pending' THEN created_at END, created_at DESC, id LIMIT ?",
                accountRow, limit + 1)
            val pending = database.execute(ConnectionCallback { connection -> countPending(connection, sessions) })!!
            AccountListing(accounts.take(limit), pending, truncated = accounts.size > limit)
        }

    override fun changeAccountStatus(accountId: Long, to: AccountStatus, now: Instant, refusal: (AccountRow) -> AccountRefusal?): AccountEdit =
        editAccount(accountId, refusal) { connection, _ ->
            // 세션을 남겨 두면 다시 승인했을 때 옛 세션이 되살아난다 — 허용 목록에서 빠진 대기인 사람에게도 세션이 있을 수 있다
            if (to == AccountStatus.SUSPENDED || to == AccountStatus.REJECTED) write(connection, "DELETE FROM account_session WHERE account_id = ?", accountId)
            readAccount(connection, "UPDATE account SET status = ?, status_changed_at = ? WHERE id = ? RETURNING $ACCOUNT_COLUMNS", to.word, timestamp(now), accountId)!!
        }

    override fun deleteAccount(accountId: Long, refusal: (AccountRow) -> AccountRefusal?): AccountEdit =
        editAccount(accountId, refusal) { connection, account -> account.also { removeAccount(connection, accountId) } }

    private fun editAccount(accountId: Long, refusal: (AccountRow) -> AccountRefusal?, edit: (Connection, AccountRow) -> AccountRow): AccountEdit =
        reach { database ->
            inTransaction(database) { connection ->
                val account = lockAccount(connection, accountId) ?: return@inTransaction AccountEdit.Refused(AccountRefusal.NOT_FOUND)
                refusal(account)?.let { return@inTransaction AccountEdit.Refused(it) }
                AccountEdit.Done(edit(connection, account))
            }
        }

    override fun createVisitor(tokenHash: String, today: LocalDate, now: Instant): Visitor =
        reach { database -> database.queryForObject(
            "INSERT INTO study_visitor (token_hash, last_visit_on, created_at) VALUES (?, ?, ?) RETURNING id, last_visit_on",
            visitorRow, tokenHash, today, timestamp(now)) }

    override fun touchVisit(visitorId: Long, today: LocalDate) {
        reach { database -> database.update("UPDATE study_visitor SET last_visit_on = ? WHERE id = ? AND last_visit_on < ?", today, visitorId, today) }
    }

    /**
     * 넣기와 그 결과 읽기는 한 트랜잭션에서(명세 16) — 넣은 뒤에 쉼이 걸려도 저장된 줄이 돌아온다.
     * 새로 넣었든 이미 있었든 저장된 줄을 다시 읽는다 — 동시에 넣은 쪽들이 모두 같은 줄을 받는다. 남의 줄이면 null.
     * 총량은 새 번호일 때만 본다 — 이미 저장된 시도의 재전송은 상한에 닿은 뒤에도 처음 결과를 받는다
     */
    override fun recordAttempt(visitorId: Long, submission: AnswerSubmission, submittedAt: Instant): StoredAttempt? =
        reach { database ->
            inTransaction(database) { connection ->
                lockVisitor(connection, visitorId, "quiz attempt")
                if (!attemptExists(connection, submission.attemptId)) {
                    writtenTotals.admit(connection, visitorId, listOf(submission.answer))
                    insertAttempt(connection, visitorId, submission, submittedAt)
                }
                readAttempt(connection, visitorId, submission.attemptId)
            }
        }

    override fun findAttempt(visitorId: Long, attemptId: UUID): StoredAttempt? =
        reach { database -> database.execute(ConnectionCallback { connection -> readAttempt(connection, visitorId, attemptId) }) }

    /** 채점 넣기와 그 결과 읽기도 연결 한 번에서(명세 16). 이 방문자의 시도가 아니면 넣지 않고 null */
    override fun recordGrade(visitorId: Long, attemptId: UUID, grade: Grade, gradedAt: Instant): StoredAttempt? =
        reach { database ->
            database.execute(ConnectionCallback { connection ->
                connection.prepareStatement(
                    """
                    INSERT INTO quiz_grade (attempt_id, grade, graded_at)
                    SELECT ?, ?, ? WHERE EXISTS (SELECT 1 FROM quiz_attempt WHERE attempt_id = ? AND visitor_id = ?)
                    ON CONFLICT (attempt_id) DO NOTHING
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, attemptId)
                    statement.setString(2, grade.name)
                    statement.setObject(3, timestamp(gradedAt))
                    statement.setObject(4, attemptId)
                    statement.setLong(5, visitorId)
                    statement.executeUpdate()
                }
                readAttempt(connection, visitorId, attemptId)
            })
        }

    override fun attemptsOf(visitorId: Long): List<AttemptSummary> =
        reach { database -> database.query("SELECT $SUMMARY_COLUMNS WHERE a.visitor_id = ? AND $VISIBLE ORDER BY a.submitted_at, a.attempt_id", summaryRow, visitorId) }

    override fun attemptsOfTopic(visitorId: Long, topicPath: String): List<AttemptSummary> =
        reach { database -> database.query(
            "SELECT $SUMMARY_COLUMNS WHERE a.visitor_id = ? AND a.topic_path = ? AND $VISIBLE ORDER BY a.submitted_at, a.attempt_id",
            summaryRow, visitorId, topicPath) }

    /** 답 본문은 질문 하나 단위(이것) · 시도 하나 · 고른 시도([answersOf])로만 읽는다(명세 16). 한 질문에 수없이 낸 답을 한 번에 메모리에 올리지 않게 최근 것만 */
    override fun attemptsOfQuestion(visitorId: Long, topicPath: String, questionNumber: Int): List<StoredAttempt> =
        reach { database -> database.query(
            "SELECT $ATTEMPT_COLUMNS WHERE a.visitor_id = ? AND a.topic_path = ? AND a.question_number = ? AND $VISIBLE " +
                "ORDER BY a.submitted_at DESC, a.attempt_id DESC LIMIT ?",
            attemptRow, visitorId, topicPath, questionNumber, QUESTION_ANSWERS).asReversed() }

    /** 시도 번호의 배열 하나로 한 번에 — 방문자 조건을 함께 건다(남의 시도는 빠진다) */
    override fun answersOf(visitorId: Long, attemptIds: Collection<UUID>): List<StoredAttempt> {
        if (attemptIds.isEmpty()) return emptyList()
        return reach { database ->
            database.execute(ConnectionCallback { connection ->
                connection.prepareStatement("SELECT $ATTEMPT_COLUMNS WHERE a.visitor_id = ? AND a.attempt_id = ANY(?) AND $VISIBLE ORDER BY a.submitted_at, a.attempt_id").use { statement ->
                    statement.setLong(1, visitorId)
                    statement.setArray(2, connection.createArrayOf("uuid", attemptIds.toTypedArray()))
                    statement.executeQuery().use { result ->
                        buildList { while (result.next()) add(attemptRow.mapRow(result, size)) }
                    }
                }
            })
        }
    }

    /** 최근 것부터 [limit] 줄을 읽어 낸 시각 오름차순으로 돌려준다 */
    override fun recentAttemptsOf(visitorId: Long, limit: Int, existingQuestionsOnly: Boolean): List<AttemptSummary> =
        reach { database -> database.query(
            "SELECT $SUMMARY_COLUMNS WHERE a.visitor_id = ? AND $VISIBLE" + (if (existingQuestionsOnly) " AND a.question_number > 0" else "") +
                " ORDER BY a.submitted_at DESC, a.attempt_id DESC LIMIT ?",
            summaryRow, visitorId, limit).asReversed() }

    /**
     * 질문 하나로 접어 읽는다 — 방문자 조건은 색인(visitor_id, …)으로 찾는다. 채점된 시도의 마지막은 낸 시각 · 시도 번호의 내림차순 첫 줄
     * (복습 계산이 시도를 낸 시각 · 시도 번호의 차례로 밟아 마지막 채점을 쓰는 것과 같은 차례). 그 줄의 낸 시각은 채점된 시도의 낸 시각의
     * 최댓값과 같다(같은 시각의 두 줄은 시도 번호로 가를 뿐 시각은 같다)
     */
    override fun questionAttemptsOf(visitorId: Long, limit: Int): List<QuestionAttempts> =
        reach { database -> database.query(QUESTION_ATTEMPTS.trimIndent(), questionAttemptsRow, visitorId, limit) }

    override fun gradedQuestionAttemptsOf(visitorId: Long, limit: Int): List<GradedQuestionAttempts> =
        reach { database -> database.query(QUESTION_ATTEMPTS.trimIndent(), gradedQuestionAttemptsRow, visitorId, limit) }

    override fun topicDayAttemptsOf(visitorId: Long, from: Instant, until: Instant): List<TopicDayAttempts> =
        reach { database -> database.query(TOPIC_DAY_ATTEMPTS.trimIndent(), topicDayAttemptsRow, visitorId, timestamp(from), timestamp(until)) }

    override fun countAttemptsBetween(visitorId: Long, from: Instant, until: Instant): Int =
        reach { database -> database.queryForObject(
            "SELECT count(*) FROM quiz_attempt WHERE visitor_id = ? AND submitted_at >= ? AND submitted_at < ?",
            Int::class.java, visitorId, timestamp(from), timestamp(until))!! }

    override fun countAttempts(visitorId: Long): Int =
        reach { database -> database.queryForObject("SELECT count(*) FROM quiz_attempt WHERE visitor_id = ?", Int::class.java, visitorId)!! }

    /** 한 문장 — 바깥 SELECT 는 지우기 전의 스냅숏을 보므로 지운 방문자의 시도 수가 나온다(시도 · 채점 · 읽음 표시 · 예측 · 대조 · 보고는 ON DELETE CASCADE). 지운 줄이 없으면 queryForObject 가 던진다 */
    override fun deleteVisitor(visitorId: Long): Int =
        reach { database -> database.queryForObject(DELETE_VISITOR.trimIndent(), Int::class.java, visitorId, false)!! }

    /**
     * 첫 답 — 방문자 줄과 시도를 한 트랜잭션으로(명세 15). 시도 번호가 남의 것이면(동시에 넣는 중인 남의 줄은 그 끝을 기다린다)
     * 되돌려 방문자 줄도 남기지 않고 null. DB 오류면 되돌려지고 DataAccessException.
     */
    override fun recordFirstAttempt(tokenHash: String, today: LocalDate, submission: AnswerSubmission, submittedAt: Instant): StoredAttempt? =
        reach { database ->
            inTransaction(database) { connection ->
                val visitorId = insertVisitor(connection, tokenHash, today, submittedAt)
                insertAttempt(connection, visitorId, submission, submittedAt)
                val stored = readAttempt(connection, visitorId, submission.attemptId)
                if (stored == null) connection.rollback()        // 남의 번호 — 방금 만든 방문자 줄까지 되돌린다
                stored
            }
        }

    override fun countVisitorsLastVisitedBefore(cutoff: LocalDate): Int =
        reach { database -> database.queryForObject("SELECT count(*) FROM study_visitor WHERE last_visit_on < ? AND account_id IS NULL", Int::class.java, cutoff)!! }

    /**
     * 한 묶음([limit] 명)만 지운다. 두 자리가 함께 돌려도 잠금으로 한 줄로 선다 — 뒤에 선 쪽은 남은 것만 지우므로 결과가 같다.
     * account_id 조건은 바깥 문장에도 건다 — 고른 뒤 로그인이 그 줄을 계정의 기록 주인으로 바꾸면 안쪽 조건은 다시 보지 않고 바깥 조건만 새 줄로 다시 본다
     */
    override fun deleteVisitorsLastVisitedBefore(cutoff: LocalDate, limit: Int): Int =
        reach { database ->
            underLock(database, PURGE_LOCK) { connection ->
                connection.prepareStatement(
                    "DELETE FROM study_visitor WHERE id IN (SELECT id FROM study_visitor WHERE last_visit_on < ? AND account_id IS NULL ORDER BY id LIMIT ?) " +
                        "AND account_id IS NULL",
                ).use { statement ->
                    statement.setObject(1, cutoff)
                    statement.setInt(2, limit)
                    statement.executeUpdate()
                }
            }
        }

    /**
     * 차례: 방문자 줄의 잠금(FOR UPDATE — 같은 방문자의 읽음 쓰기가 여기서 한 줄로 선다) → 그 주제의 가장 나중의 상태 → 그날의 건수 → 넣기.
     * 같은 상태의 재요청은 건수를 보기 전에 끝난다(상한에 닿았어도 넣지 않고 그 상태를 돌려준다). 고치거나 지우는 SQL 이 없다
     */
    override fun recordReadingMark(
        visitorId: Long, topicPath: String, read: Boolean, markedAt: Instant, dayStart: Instant, dayEnd: Instant, dailyLimit: Int,
    ): ReadingMarkWrite =
        reach { database ->
            inTransaction(database) { connection ->
                lockVisitor(connection, visitorId, "reading mark")
                val latest = connection.prepareStatement(
                    "SELECT is_read, marked_at FROM reading_mark WHERE visitor_id = ? AND topic_path = ? ORDER BY mark_id DESC LIMIT 1",
                ).use { statement ->
                    statement.setLong(1, visitorId)
                    statement.setString(2, topicPath)
                    statement.executeQuery().use { result ->
                        if (result.next()) result.getBoolean("is_read") to result.getObject("marked_at", OffsetDateTime::class.java).toInstant() else null
                    }
                }
                // 표시가 없는 주제는 "안 읽음" — 그 상태의 재요청(read=false)도 넣지 않는다
                if ((latest?.first ?: false) == read) return@inTransaction ReadingMarkWrite.Unchanged(latest?.second)
                val marksToday = connection.prepareStatement(
                    "SELECT count(*) FROM reading_mark WHERE visitor_id = ? AND marked_at >= ? AND marked_at < ?",
                ).use { statement ->
                    statement.setLong(1, visitorId)
                    statement.setObject(2, timestamp(dayStart))
                    statement.setObject(3, timestamp(dayEnd))
                    statement.executeQuery().use { result -> result.next(); result.getInt(1) }
                }
                if (marksToday >= dailyLimit) return@inTransaction ReadingMarkWrite.DailyLimitReached
                ReadingMarkWrite.Saved(insertReadingMark(connection, visitorId, topicPath, read, markedAt))
            }
        }

    override fun recordFirstReadingMark(tokenHash: String, today: LocalDate, topicPath: String, markedAt: Instant): Instant =
        reach { database ->
            inTransaction(database) { connection ->
                insertReadingMark(connection, insertVisitor(connection, tokenHash, today, markedAt), topicPath, true, markedAt)
            }
        }

    override fun readingMarksOf(visitorId: Long): List<ReadingMark> =
        reach { database -> database.query(READING_MARKS.trimIndent(), readingMarkRow, visitorId) }

    /** 같은 시도의 두 번째 넣기는 아무것도 하지 않는다(`ON CONFLICT DO NOTHING` — 고치는 SQL 이 없다) */
    override fun recordOpinion(opinion: QuizOpinion): Boolean =
        reach { database -> database.update(INSERT_OPINION.trimIndent(), opinion.attemptId, opinion.text, opinion.suggestedGrade?.name,
            opinion.source.word, timestamp(opinion.createdAt)) == 1 }

    override fun studyRecordsOf(visitorId: Long, topicPath: String): StudyTopicRecords =
        reach { database -> database.execute(ConnectionCallback { connection -> readStudyRecords(connection, visitorId, topicPath) }) }

    override fun recordPrediction(visitorId: Long, prediction: StudyPrediction, isCurrent: (StudyTopicRecords) -> Boolean,
                                  dayStart: Instant, dayEnd: Instant, dailyLimit: Int): StudyWrite =
        recordStudy(visitorId, StudyTable.PREDICTION, prediction.predictionId, prediction.topicPath, prediction.sectionId, isCurrent, dayStart, dayEnd, dailyLimit,
            alreadyIn = { records -> records.predictions.any { it.sectionId == prediction.sectionId } },
            text = prediction.text, insert = { connection -> insertPrediction(connection, visitorId, prediction) })

    override fun recordContrast(visitorId: Long, contrast: StudyContrast, isCurrent: (StudyTopicRecords) -> Boolean,
                                dayStart: Instant, dayEnd: Instant, dailyLimit: Int,
                                onSaved: (StudyTopicRecords, StudyTopicRecords, (TopicReport) -> TopicReportWrite) -> Unit): StudyWrite =
        recordStudy(visitorId, StudyTable.CONTRAST, contrast.contrastId, contrast.topicPath, contrast.sectionId, isCurrent, dayStart, dayEnd, dailyLimit,
            alreadyIn = { records -> records.contrasts.any { it.sectionId == contrast.sectionId } },
            text = contrast.explanation, insert = { connection -> insertContrast(connection, visitorId, contrast) }, onSaved = onSaved)

    /**
     * 예측 · 대조의 묶음 — 방문자 줄의 잠금(FOR UPDATE) → 같은 번호(내 것이고 같은 주제 · 절이면 처음 결과 = 지금의 기록 · 남의 것이거나
     * 다른 주제 · 절이면 거절 — 고침 2 의 2) → 이미 낸 절 → 지금 상태의 판정 →
     * 그날(한국 날짜 — 부르는 쪽이 [dayStart, dayEnd) 로 준다)의 수 → 쓴 글의 총량 → 넣기. 고치거나 지우는 SQL 이 없다.
     * 넣기가 아무것도 넣지 못하면(다른 방문자가 같은 번호를 동시에 넣어 그 끝을 기다린 뒤) 번호의 주인으로 다시 가른다 — UNIQUE 위반이 500 이 되지 않는다.
     * 새로 넣었으면 [onSaved] 를 같은 묶음 안에서 부른다(넣기 전 · 뒤의 기록과 savepoint 의 보고 넣기 — T6a ①)
     */
    private fun recordStudy(
        visitorId: Long, table: StudyTable, id: UUID, topicPath: String, sectionId: String, isCurrent: (StudyTopicRecords) -> Boolean,
        dayStart: Instant, dayEnd: Instant, dailyLimit: Int, alreadyIn: (StudyTopicRecords) -> Boolean, text: String?, insert: (Connection) -> Int,
        onSaved: (StudyTopicRecords, StudyTopicRecords, (TopicReport) -> TopicReportWrite) -> Unit = { _, _, _ -> },
    ): StudyWrite =
        reach { database ->
            inTransaction(database) { connection ->
                lockVisitor(connection, visitorId, table.table)
                val mine = StudyRowPlace(visitorId, topicPath, sectionId)
                when (studyPlaceOf(connection, table, id)) {
                    null -> Unit
                    mine -> return@inTransaction StudyWrite.Stored(readStudyRecords(connection, visitorId, topicPath), StudyWriteResult.REPLAYED)
                    else -> return@inTransaction StudyWrite.IdTaken
                }
                val records = readStudyRecords(connection, visitorId, topicPath)
                if (alreadyIn(records)) return@inTransaction StudyWrite.Stored(records, StudyWriteResult.ALREADY)
                if (!isCurrent(records)) return@inTransaction StudyWrite.NotCurrent
                val today = connection.prepareStatement(
                    "SELECT count(*) FROM ${table.table} WHERE visitor_id = ? AND submitted_at >= ? AND submitted_at < ?",
                ).use { statement ->
                    statement.setLong(1, visitorId)
                    statement.setObject(2, timestamp(dayStart))
                    statement.setObject(3, timestamp(dayEnd))
                    statement.executeQuery().use { result -> result.next(); result.getInt(1) }
                }
                if (today >= dailyLimit) return@inTransaction StudyWrite.DailyLimitReached
                writtenTotals.admit(connection, visitorId, listOf(text))
                if (insert(connection) == 1) {
                    val after = readStudyRecords(connection, visitorId, topicPath)
                    onSaved(records, after) { report -> insertReportUnderSavepoint(connection, visitorId, report) }
                    return@inTransaction StudyWrite.Stored(after, StudyWriteResult.SAVED)
                }
                // 넣지 못함 — 같은 번호를 다른 방문자가 막 넣었다(이 방문자의 절은 잠금 아래에서 비어 있음을 보았다)
                when (studyPlaceOf(connection, table, id)) {
                    mine -> StudyWrite.Stored(readStudyRecords(connection, visitorId, topicPath), StudyWriteResult.REPLAYED)
                    null -> throw org.springframework.dao.IncorrectResultSizeDataAccessException("study ${table.table} not inserted", 1)
                    else -> StudyWrite.IdTaken
                }
            }
        }

    /** 첫 예측 — 방문자 줄과 예측을 한 트랜잭션으로. 예측 번호가 남의 것이면(동시에 넣는 중인 남의 줄은 그 끝을 기다린다) 되돌려 방문자 줄도 남기지 않고 null */
    override fun recordFirstPrediction(tokenHash: String, today: LocalDate, prediction: StudyPrediction): StudyTopicRecords? =
        reach { database ->
            inTransaction(database) { connection ->
                val visitorId = insertVisitor(connection, tokenHash, today, prediction.submittedAt)
                if (insertPrediction(connection, visitorId, prediction) == 1) {
                    readStudyRecords(connection, visitorId, prediction.topicPath)
                } else {
                    connection.rollback()        // 남의 번호 — 방금 만든 방문자 줄까지 되돌린다
                    null
                }
            }
        }

    /** 시도 번호의 배열 하나로 한 번에 읽는다 — 빈 목록이면 DB 에 닿지 않는다 */
    override fun opinionsOf(attemptIds: Collection<UUID>): List<QuizOpinion> {
        if (attemptIds.isEmpty()) return emptyList()
        return reach { database ->
            database.execute(ConnectionCallback { connection ->
                connection.prepareStatement(OPINIONS).use { statement ->
                    statement.setArray(1, connection.createArrayOf("uuid", attemptIds.toTypedArray()))
                    statement.executeQuery().use { result ->
                        buildList { while (result.next()) add(opinionRow.mapRow(result, size)) }
                    }
                }
            })
        }
    }

    override fun studyAttemptOf(visitorId: Long, attemptId: UUID): StudyAttemptRecord? =
        reach { database -> database.execute(ConnectionCallback { connection ->
            connection.prepareStatement("SELECT $STUDY_ATTEMPT_COLUMNS WHERE a.attempt_id = ? AND a.visitor_id = ? AND s.round = 'learn'").use { statement ->
                statement.setObject(1, attemptId)
                statement.setLong(2, visitorId)
                statement.executeQuery().use { result -> if (result.next()) studyAttemptOf(result) else null }
            }
        }) }

    override fun isStudyFlowAttempt(visitorId: Long, attemptId: UUID): Boolean = reach { database ->
        database.queryForObject("SELECT EXISTS (SELECT 1 FROM quiz_attempt a $VISIBILITY_JOIN WHERE a.attempt_id = ? AND a.visitor_id = ? " +
            "AND (s.attempt_id IS NOT NULL OR r.attempt_id IS NOT NULL))", Boolean::class.java, attemptId, visitorId) == true
    }

    /** 표마다 visitor_id 로 시작하는 UNIQUE 가 있다. 대조 · 힌트 · 연결은 예측 뒤에만 생기지만(StudySectionStates) 표 사이의 외래 키가 없어 함께 본다 */
    override fun hasStudyRecord(visitorId: Long): Boolean =
        reach { database -> database.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM study_prediction WHERE visitor_id = ?) OR EXISTS (SELECT 1 FROM study_contrast WHERE visitor_id = ?) " +
                "OR EXISTS (SELECT 1 FROM study_hint WHERE visitor_id = ?) OR EXISTS (SELECT 1 FROM study_connection WHERE visitor_id = ?)",
            Boolean::class.java, visitorId, visitorId, visitorId, visitorId) == true }

    override fun reviewRecordsOf(visitorId: Long, dayStart: Instant, dayEnd: Instant): ReviewRecords =
        reach { database -> database.execute(ConnectionCallback { connection -> readReviewRecords(connection, visitorId, dayStart, dayEnd) }) }

    /** 한 문장(자동 커밋) — 같은 키는 `ON CONFLICT DO NOTHING`(동시에 넣으면 뒤의 것이 앞 묶음의 끝을 기다린 뒤 아무것도 하지 않는다) · FK 위반은 방문자가 지워진 것 */
    override fun insertTopicReport(visitorId: Long, report: TopicReport): TopicReportWrite =
        reach { database ->
            database.execute(ConnectionCallback { connection ->
                try {
                    if (insertReport(connection, visitorId, report) == 1) TopicReportWrite.Saved else TopicReportWrite.Exists
                } catch (error: SQLException) {
                    if (error.sqlState == FOREIGN_KEY_VIOLATION) TopicReportWrite.VisitorGone else TopicReportWrite.Failed(error.javaClass.simpleName)
                }
            })!!
        }

    override fun pathReportKeysOf(visitorId: Long): Set<Pair<String, String>> =
        reach { database -> database.query("SELECT topic_path, version FROM topic_report WHERE visitor_id = ? AND kind = ?",
            { row, _ -> row.getString("topic_path") to row.getString("version") }, visitorId, TopicReportKind.PATH_COMPLETED.word).toSet() }

    override fun topicReportsOf(visitorId: Long, limit: Int, offset: Int): List<TopicReport> =
        reach { database -> database.query(
            "SELECT report_id, topic_path, kind, version, content_sha, metrics::text AS metrics, created_at FROM topic_report " +
                "WHERE visitor_id = ? ORDER BY created_at DESC, report_id DESC LIMIT ? OFFSET ?",
            topicReportRow, visitorId, limit, offset) }

    /**
     * 인출의 쓰기 묶음 — 한 트랜잭션에서 방문자 줄을 잠그고(FOR UPDATE) [work] 에 그 연결의 읽기 · 넣기를 준다. 넣기는 `ON CONFLICT` 없이 —
     * 남이 같은 번호를 막 넣었으면 키 위반(DataAccessException)으로 묶음 전체가 되돌려진다(요소 확인만 처음 것이 남는다)
     */
    override fun <T> inStudyLock(visitorId: Long, topicPath: String, work: (StudyRetrieveSession) -> T): T =
        reach { database ->
            inTransaction(database) { connection ->
                lockVisitor(connection, visitorId, "study retrieve")
                work(SqlStudyRetrieveSession(connection, visitorId, topicPath, writtenTotals))
            }
        }

    /** [inStudyLock] 의 연결 하나 위의 읽기 · 넣기 */
    private class SqlStudyRetrieveSession(
        private val connection: Connection, private val visitorId: Long, private val topicPath: String, private val writtenTotals: WrittenTotals,
    ) : StudyRetrieveSession {
        override fun records(): StudyTopicRecords = readStudyRecords(connection, visitorId, topicPath)

        override fun attemptOwner(attemptId: UUID): StudyRowOwner? = ownerOf(connection,
            "SELECT a.visitor_id, a.topic_path, a.question_number, COALESCE(s.round = 'learn', false), r.attempt_id IS NOT NULL " +
                "FROM quiz_attempt a $VISIBILITY_JOIN WHERE a.attempt_id = ?", attemptId)

        override fun hintOwner(hintId: UUID): StudyRowOwner? =
            ownerOf(connection, "SELECT visitor_id, topic_path, question_number, true FROM study_hint WHERE hint_id = ?", hintId)

        override fun connectionOwner(connectionId: UUID): StudyRowOwner? =
            ownerOf(connection, "SELECT visitor_id, topic_path, NULL, true FROM study_connection WHERE connection_id = ?", connectionId)

        override fun count(what: StudyDailyCount, dayStart: Instant, dayEnd: Instant): Int =
            connection.prepareStatement(DAILY_COUNTS.getValue(what)).use { statement ->
                statement.setLong(1, visitorId)
                statement.setObject(2, timestamp(dayStart))
                statement.setObject(3, timestamp(dayEnd))
                statement.executeQuery().use { result -> result.next(); result.getInt(1) }
            }

        override fun insertHint(hint: StudyHint) {
            writtenTotals.admit(connection, visitorId, listOf(hint.draft))
            insert(connection, "INSERT INTO study_hint (hint_id, visitor_id, topic_path, question_number, slot, draft, opened_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                hint.hintId, visitorId, hint.topicPath, hint.questionNumber, hint.slot, hint.draft, hint.openedAt)
        }

        override fun insertAttempt(attempt: NewStudyAttempt) {
            val submission = attempt.submission
            writtenTotals.admit(connection, visitorId, listOf(submission.answer), byLearner = attempt.kind == StudyAttemptKind.ANSWER)
            insert(connection, "INSERT INTO quiz_attempt (attempt_id, visitor_id, topic_path, question_number, answer, content_sha, question_hash, submitted_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", submission.attemptId, visitorId, submission.topicPath, submission.questionNumber, submission.answer,
                submission.contentSha, submission.questionHash, attempt.submittedAt)
            insert(connection, "INSERT INTO study_attempt (attempt_id, kind, ordinal, hints_used, study_sha, element_count, submitted_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                submission.attemptId, attempt.kind.name, attempt.ordinal, attempt.hintsUsed, submission.contentSha, attempt.elementCount, attempt.submittedAt)
            attempt.grade?.let { grade -> insertGrade(submission.attemptId, grade, attempt.submittedAt) }
        }

        override fun insertChecks(checks: List<StudyElementCheck>): Int = checks.sumOf { check ->
            insert(connection, "INSERT INTO study_element_check (attempt_id, source, element_no, present, quote, created_at) VALUES (?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT DO NOTHING", check.attemptId, check.source.word, check.elementNo, check.present, check.quote, check.createdAt)
        }

        override fun insertGrade(attemptId: UUID, grade: Grade, gradedAt: Instant) {
            insert(connection, "INSERT INTO quiz_grade (attempt_id, grade, graded_at) VALUES (?, ?, ?)", attemptId, grade.name, gradedAt)
        }

        override fun insertConnections(connections: List<StudyConnection>) {
            writtenTotals.admit(connection, visitorId, connections.map { it.text })
            connections.forEach { row ->
                insert(connection, "INSERT INTO study_connection (connection_id, visitor_id, topic_path, slot, text, submitted_at) VALUES (?, ?, ?, ?, ?, ?)",
                    row.connectionId, visitorId, row.topicPath, row.slot, row.text, row.submittedAt)
            }
        }

        override fun reviewRecords(dayStart: Instant, dayEnd: Instant): ReviewRecords = readReviewRecords(connection, visitorId, dayStart, dayEnd)

        override fun giveUpReviewAttempt(attemptId: UUID, giveUpId: UUID, gradedAt: Instant) {
            insertGrade(attemptId, Grade.WRONG, gradedAt)
            connection.prepareStatement("UPDATE review_attempt SET give_up_id = ? WHERE attempt_id = ?").use { statement ->
                statement.setObject(1, giveUpId)
                statement.setObject(2, attemptId)
                check(statement.executeUpdate() == 1) { "review_attempt missing for the give up" }
            }
        }

        override fun reviewGiveUpOwner(giveUpId: UUID): StudyRowOwner? = ownerOf(connection,
            "SELECT a.visitor_id, a.topic_path, a.question_number, false, true FROM review_attempt r JOIN quiz_attempt a ON a.attempt_id = r.attempt_id " +
                "WHERE r.give_up_id = ?", giveUpId)

        override fun questionAttempts(topicPath: String, questionNumber: Int): List<AttemptSummary> =
            connection.prepareStatement("SELECT $SUMMARY_COLUMNS WHERE a.visitor_id = ? AND a.topic_path = ? AND a.question_number = ? AND $VISIBLE " +
                "ORDER BY a.submitted_at, a.attempt_id").use { statement ->
                statement.setLong(1, visitorId)
                statement.setString(2, topicPath)
                statement.setInt(3, questionNumber)
                statement.executeQuery().use { result -> buildList { var index = 0; while (result.next()) add(summaryRow.mapRow(result, index++)!!) } }
            }

        override fun insertReviewAttempt(attempt: NewReviewAttempt) {
            val submission = attempt.submission
            writtenTotals.admit(connection, visitorId, listOf(submission.answer), byLearner = attempt.giveUpId == null)
            insert(connection, "INSERT INTO quiz_attempt (attempt_id, visitor_id, topic_path, question_number, answer, content_sha, question_hash, submitted_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", submission.attemptId, visitorId, submission.topicPath, submission.questionNumber, submission.answer,
                submission.contentSha, submission.questionHash, attempt.submittedAt)
            insert(connection, "INSERT INTO review_attempt (attempt_id, variant, submitted_at, give_up_id) VALUES (?, ?, ?, ?)", submission.attemptId, attempt.variant,
                attempt.submittedAt, attempt.giveUpId)
            attempt.elementCount?.let { elementCount ->
                insert(connection, "INSERT INTO study_attempt (attempt_id, kind, round, ordinal, hints_used, study_sha, element_count, submitted_at) " +
                    "VALUES (?, ?, 'review', 1, 0, ?, ?, ?)", submission.attemptId, if (attempt.grade == null) "ANSWER" else "GIVE_UP",
                    submission.contentSha, elementCount, attempt.submittedAt)
            }
            attempt.grade?.let { grade -> insertGrade(submission.attemptId, grade, attempt.submittedAt) }
        }

        override fun insertTopicReport(report: TopicReport): TopicReportWrite = insertReportUnderSavepoint(connection, visitorId, report)
    }
}
