package xyz.junproject.backend.progress.infra

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.AbstractDataSource
import org.springframework.jdbc.support.SQLStateSQLExceptionTranslator
import xyz.junproject.backend.progress.usecase.TopicReport
import xyz.junproject.backend.progress.usecase.TopicReportKind
import xyz.junproject.backend.progress.usecase.TopicReportWrite
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Savepoint
import java.time.Instant
import java.util.UUID

/**
 * T6a ① — 묶음 안의 보고 넣기(`ProgressStore` 의 savepoint 넣기)가 savepoint 를 만들지 못하거나 되돌리지 못하면 DataAccessResourceFailureException 을
 * 던져 묶음 전체가 실패한다(설계가 받아들인 경우 — 서비스는 그대로 던져 503). 넣기만 실패하면 savepoint 까지 되돌리고 FAILED 를 돌려준다.
 * DB 없이 — 연결을 흉내 내는 대리 객체로 저장소의 공개 입구(인출의 쓰기 묶음)를 부른다
 */
class TopicReportSavepointTest {
    private val report = TopicReport(UUID.randomUUID(), "cs/os/81-tally-plain", TopicReportKind.STUDY_DONE, "v", "a".repeat(40), "{}", Instant.parse("2026-12-23T01:00:00Z"))

    /** 연결의 흉내 — [failSetSavepoint] · [failInsert] · [failRollbackToSavepoint] 로 실패를 고른다. 불린 이름은 [calls] 에 남는다 */
    private class ScriptedConnection(val failSetSavepoint: Boolean, val failInsert: Boolean, val failRollbackToSavepoint: Boolean) {
        val calls = mutableListOf<String>()

        private fun <T> permissive(type: Class<T>, answer: (String, Array<Any?>?) -> Any? = { _, _ -> NOT_HANDLED }): T =
            type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, arguments ->
                val handled = answer(method.name, arguments)
                if (handled !== NOT_HANDLED) return@newProxyInstance handled
                when {
                    method.name == "next" && type == ResultSet::class.java -> true            // 방문자 줄의 잠금이 한 줄을 본다
                    method.name == "toString" -> "scripted-${type.simpleName}"
                    method.name == "hashCode" -> System.identityHashCode(this)
                    method.name == "equals" -> false
                    method.returnType == java.lang.Boolean.TYPE -> false
                    method.returnType == Integer.TYPE -> 0
                    method.returnType == java.lang.Long.TYPE -> 0L
                    method.returnType == Void.TYPE -> Unit
                    method.returnType.isInterface && method.returnType.name.startsWith("java.sql") -> permissive(method.returnType)
                    else -> null
                }
            })

        val connection: Connection = permissive(Connection::class.java) { name, arguments ->
            when (name) {
                "getAutoCommit" -> true
                "setSavepoint" -> {
                    calls += "setSavepoint"
                    if (failSetSavepoint) throw SQLException("savepoint refused (fake)", "08006")
                    permissive(Savepoint::class.java)
                }
                "rollback" -> {
                    if (arguments?.size == 1) {
                        calls += "rollbackToSavepoint"
                        if (failRollbackToSavepoint) throw SQLException("connection lost (fake)", "08006")
                    } else {
                        calls += "rollback"
                    }
                    Unit
                }
                "prepareStatement" -> {
                    val sql = arguments!![0] as String
                    if (sql.startsWith("INSERT INTO topic_report")) {
                        calls += "insertReport"
                        if (failInsert) throw SQLException("insert failed (fake)", "23514")
                    }
                    permissive(java.sql.PreparedStatement::class.java)
                }
                else -> NOT_HANDLED
            }
        }

        companion object {
            val NOT_HANDLED = Any()
        }
    }

    private fun storeOver(scripted: ScriptedConnection): ProgressStore {
        val dataSource = object : AbstractDataSource() {
            override fun getConnection(): Connection = scripted.connection
            override fun getConnection(username: String?, password: String?): Connection = scripted.connection
        }
        return ProgressStore(JdbcTemplate(dataSource).apply { exceptionTranslator = SQLStateSQLExceptionTranslator() })
    }

    @Test
    fun `savepoint 를 만들지 못하면 묶음 안의 보고 넣기가 DataAccessResourceFailureException 을 던져 묶음 전체가 되돌려진다`() {
        // 고장 내기: setSavepoint 둘레의 SQLException 잡기를 빼면 JdbcTemplate 이 바꾼 다른 예외(이름 · 문구가 다름)가 나와 빨강
        val scripted = ScriptedConnection(failSetSavepoint = true, failInsert = false, failRollbackToSavepoint = false)
        val failure = assertThrows(Exception::class.java) {
            storeOver(scripted).inStudyLock(1L, report.topicPath) { session -> session.insertTopicReport(report) }
        }
        assertEquals(DataAccessResourceFailureException::class.java, failure.javaClass, "던진 것: $failure")
        assertEquals("report savepoint could not be set", failure.message?.substringBefore(";"))
        assertFalse("insertReport" in scripted.calls, "savepoint 없이 넣었다: ${scripted.calls}")
        assertTrue("rollback" in scripted.calls, "묶음을 되돌리지 않았다: ${scripted.calls}")
    }

    @Test
    fun `넣기가 실패한 뒤 savepoint 로 되돌리지 못하면 DataAccessResourceFailureException 을 던져 묶음 전체가 되돌려진다`() {
        // 고장 내기: rollback(savepoint) 둘레의 SQLException 잡기를 빼면 JdbcTemplate 이 바꾼 다른 예외가 나와 빨강
        val scripted = ScriptedConnection(failSetSavepoint = false, failInsert = true, failRollbackToSavepoint = true)
        val failure = assertThrows(Exception::class.java) {
            storeOver(scripted).inStudyLock(1L, report.topicPath) { session -> session.insertTopicReport(report) }
        }
        assertEquals(DataAccessResourceFailureException::class.java, failure.javaClass, "던진 것: $failure")
        assertEquals("report savepoint could not be rolled back", failure.message?.substringBefore(";"))
        assertEquals(listOf("setSavepoint", "insertReport", "rollbackToSavepoint", "rollback"), scripted.calls.filter { it != "commit" })
    }

    @Test
    fun `넣기만 실패하면 savepoint 까지 되돌리고 FAILED 를 돌려주며 묶음은 이어 커밋된다`() {
        val scripted = ScriptedConnection(failSetSavepoint = false, failInsert = true, failRollbackToSavepoint = false)
        val written = storeOver(scripted).inStudyLock(1L, report.topicPath) { session -> session.insertTopicReport(report) }
        assertEquals(TopicReportWrite.Failed("SQLException"), written)
        assertEquals(listOf("setSavepoint", "insertReport", "rollbackToSavepoint"), scripted.calls)
    }
}
