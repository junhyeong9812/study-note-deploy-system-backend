package xyz.junproject.backend.shared.infra

import xyz.junproject.backend.indexing.usecase.DocumentReader

import xyz.junproject.backend.content.domain.PathGuard
import xyz.junproject.backend.content.usecase.ChangeKind
import xyz.junproject.backend.content.usecase.ChangedDoc
import xyz.junproject.backend.content.usecase.CommitChanges
import xyz.junproject.backend.content.usecase.DocHistory
import xyz.junproject.backend.content.usecase.DocRevision
import xyz.junproject.backend.content.usecase.NoteSourcePort

import xyz.junproject.backend.sync.usecase.ShaUnresolvableException
import xyz.junproject.backend.practice.usecase.PracticeSourcePort
import xyz.junproject.backend.practice.usecase.TreeEntry
import xyz.junproject.backend.practice.usecase.TreeEntryKind

import xyz.junproject.backend.sync.usecase.HistoryState
import xyz.junproject.backend.sync.usecase.SourceControlPort

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.time.Duration
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** study-note clone 볼륨 관리 — shell git (es-index.md D5-1: diff가 색인 입력의 정본). */
@Component
class GitRepository(
    private val repoDir: File,
    /** git 실행 파일 — 테스트가 가짜 git 으로 바꾼다 */
    private val gitCommand: String = "git",
    /** 요청 중의 읽기(readFileAt · currentHead · readFilesAt 의 글 하나)의 시간 제한(명세 23 — 기본 5초). 내용 동기화 · 목록 명령은 [syncTimeout] */
    private val requestTimeout: Duration = REQUEST_TIMEOUT,
    /** 내용 동기화 · 목록 명령의 시간 제한(명령마다) — 테스트가 짧게 바꾼다 */
    private val syncTimeout: Duration = SYNC_TIMEOUT,
    /** 깊게 받기(`fetch --unshallow`)의 시간 제한 — 평소 명령의 [syncTimeout] 과 따로. 테스트가 짧게 바꾼다 */
    private val deepenTimeout: Duration = DEEPEN_TIMEOUT,
    /** 시간 초과 때 종료 신호를 보낸 뒤 강제로 끊기 전까지 기다리는 시간 — 테스트가 짧게 바꾼다 */
    private val terminationGrace: Duration = TERMINATION_GRACE,
    /** 요청 때 띄우는 글 하나의 이력 읽기를 함께 몇 개까지 — 넘는 요청은 기다리지 않고 장애(IllegalStateException) */
    private val historyReadConcurrency: Int = HISTORY_READ_CONCURRENCY,
    /** 글 여럿을 한 번에 읽는 [readFilesAt] 전체의 시간 상한 — 테스트가 짧게 바꾼다 */
    private val batchTimeout: Duration = BATCH_TIMEOUT,
) : SourceControlPort, NoteSourcePort, DocumentReader, PracticeSourcePort {
    // ── 실습용 읽기(명세 ⑭ §19 · §20) — 판은 전체 커밋 SHA 로 굳히고, 파일은 트리 항목의 객체 ID 로만 읽는다(경로 글자를 객체 지정자로 넘기지 않는다) ──

    /** 지금 판의 전체 커밋 SHA — 요청 중의 읽기([requestTimeout] · 기다림 없이 끊음). 꼴은 부르는 쪽이 본다 */
    override fun currentCommit(): String =
        String(readForPractice("rev-parse", "--verify", "-q", "HEAD^{commit}"), Charsets.UTF_8).trim()

    /**
     * [commit] 판에서 [folder] 아래의 항목 전부(재귀 · 폴더 기준 상대 경로). 폴더가 없거나 파일이면 빈 목록 — 경로는 `--` 뒤에 `<폴더>/` 로
     * 넘겨(앞부분만 같은 폴더를 고르지 않는다) 그 폴더 아래만 받는다. 판은 40자 16진만(아니면 IllegalArgumentException)
     */
    override fun listTree(commit: String, folder: String): List<TreeEntry> {
        require(OBJECT_ID.matches(commit)) { "판의 꼴이 틀렸다" }
        val output = String(readForPractice("--literal-pathspecs", "-c", "core.quotepath=off", "ls-tree", "-r", "-z", "-l", "--full-tree", commit, "--", "$folder/"),
            Charsets.UTF_8)
        return output.split('\u0000').map { it.trimStart('\n') }.filter { it.isNotEmpty() }.mapNotNull { line ->
            // <mode> SP <type> SP <object> SP <size> TAB <path>
            val path = line.substringAfter('\t', "")
            val (mode, _, objectId, size) = line.substringBefore('\t').trim().split(Regex(" +")).also {
                check(it.size == 4 && OBJECT_ID.matches(it[2])) { "ls-tree 출력을 읽지 못했다: ${line.take(120)}" }
            }
            if (!path.startsWith("$folder/")) return@mapNotNull null
            val kind = when (mode) {
                "100644", "100755" -> TreeEntryKind.FILE
                "120000" -> TreeEntryKind.SYMLINK
                "160000" -> TreeEntryKind.SUBMODULE
                else -> error("ls-tree 의 모르는 종류: $mode")
            }
            TreeEntry(path.removePrefix("$folder/"), kind, objectId, size.toLongOrNull())
        }
    }

    /** 객체 ID(40자 16진 — 아니면 IllegalArgumentException)의 blob 바이트 그대로. 실패 · 시간 초과는 IllegalStateException */
    override fun readBlob(objectId: String): ByteArray {
        require(OBJECT_ID.matches(objectId)) { "객체 ID 의 꼴이 틀렸다" }
        return readForPractice("cat-file", "blob", objectId)
    }

    /**
     * 실습용 읽기의 git — 표준 출력을 바이트 그대로(줄을 나누지 않는다) · 표준 오류는 따로. 프로세스와 출력 읽기가 [requestTimeout] **하나**를 나눠 쓴다:
     * git 이 끝났어도 출력을 쥔 아래 프로세스 때문에 읽기가 기한 안에 끝나지 않거나, 읽기가 예외로 끝나거나, 0 이 아닌 값으로 끝나면(일부를 썼어도)
     * 빈 내용이 아니라 IllegalStateException
     */
    private fun readForPractice(vararg arguments: String): ByteArray {
        val deadline = System.nanoTime() + requestTimeout.toNanos()
        fun left(): Long = maxOf(0L, (deadline - System.nanoTime()) / 1_000_000)
        val builder = ProcessBuilder(gitCommand, *arguments).directory(repoDir)
        builder.environment()["LC_ALL"] = "C"
        // 시작하지 못함(없는 실행 파일 · 없는 폴더)도 글 저장소의 장애다 — 500 이 아니라 503(§22)
        val process = try {
            builder.start()
        } catch (failure: java.io.IOException) {
            throw IllegalStateException("git 을 시작하지 못했다: ${failure.javaClass.simpleName}", failure)
        }
        val content = AtomicReference<ByteArray?>()
        val failure = AtomicReference<Throwable?>()
        val errorText = AtomicReference("")
        val reader = Thread.ofVirtual().start {
            try { content.set(process.inputStream.readAllBytes()) } catch (error: Throwable) { failure.set(error) }
        }
        val errorReader = Thread.ofVirtual().start {
            runCatching { errorText.set(process.errorStream.bufferedReader().readText()) }
        }
        // 끝까지 기다려 다 읽었을 때만 정리를 건너뛴다 — 기한 · 실패 · 기다리다 중단(인터럽트)된 모든 길에서 프로세스와 그 아래를 끝낸다
        var finished = false
        try {
            val exited = process.waitFor(left(), TimeUnit.MILLISECONDS)
            if (exited) reader.join(Duration.ofMillis(left()))
            if (!exited || reader.isAlive) {
                // 아래 프로세스가 출력을 쥐고 있으면 읽기가 풀리지 않는다 — 함께 끝내고, 그래도 남은 읽기는 버린다(실패로 답한다)
                error("git timeout(${requestTimeout.toMillis()}ms): ${arguments.firstOrNull { !it.startsWith("-") } ?: "git"}")
            }
            failure.get()?.let { error -> throw IllegalStateException("git 출력을 읽지 못했다(${arguments.joinToString(" ").take(120)}): ${error.javaClass.simpleName}") }
            errorReader.join(Duration.ofMillis(maxOf(1L, left())))
            check(process.exitValue() == 0) { "git 실패(${arguments.joinToString(" ").take(120)}): ${errorText.get().take(300)}" }
            finished = true
            return content.get() ?: error("git 출력이 없다")
        } catch (interrupted: InterruptedException) {
            // 기다리는 쪽이 떠났다 — 인터럽트를 삼키지 않고 다시 세운 뒤 장애로 답한다(정리는 finally)
            Thread.currentThread().interrupt()
            throw IllegalStateException("git 읽기를 기다리다 중단됐다", interrupted)
        } finally {
            if (!finished) {
                stop(process, Duration.ZERO)
                // 프로세스가 끝나면 읽기는 파이프가 닫혀 풀린다 — 출력을 쥔 아래 프로세스가 남아도 가상 스레드라 요청을 붙잡지 않는다
                reader.interrupt()
                errorReader.interrupt()
            }
        }
    }

    @Autowired
    constructor() : this(File(System.getenv("REPO_DIR") ?: "/data/study-note/repo"), deepenTimeout = deepenTimeoutFromEnvironment())

    private val remote = System.getenv("STUDY_NOTE_REMOTE")
        ?: "https://github.com/junhyeong9812/study-note.git"

    /** 글 하나의 이력 읽기의 자리 — [historyReadConcurrency] 개 */
    private val historyReads = Semaphore(historyReadConcurrency)

    /** 마지막 동기화가 알아낸 이력의 상태 — 요청 스레드들이 읽는다. 값 하나를 통째로 바꿔 끼운다 */
    @Volatile private var history: HistoryState = HistoryState.UNKNOWN

    /**
     * 내용 저장소를 전체 이력으로 받는다 — `--depth` 로 받지 않는다(깊은 저장소에 `fetch --depth` 를 돌리면 다시 얕아진다).
     * 이미 있는 저장소가 얕으면 평소의 받기 전에 한 번 깊게 받는다. 깊게 받기 · 얕은지 묻기의 실패는 [history] 에 쥐고
     * 평소의 동기화를 계속한다(다음 동기화에서 다시 시도). 평소의 받기 · reset 의 실패는 그대로 던진다.
     */
    override fun syncToRemoteHead(): String {
        if (!File(repoDir, ".git").exists()) {
            repoDir.parentFile.mkdirs()
            run("clone", remote, repoDir.absolutePath, workDir = repoDir.parentFile)
            history = historyAfterReceiving()
        } else {
            history = deepenIfShallow()
            run("fetch", "origin", "main")
            run("reset", "--hard", "origin/main")
        }
        return run("rev-parse", "HEAD").trim()
    }

    override fun historyState(): HistoryState = history

    /** 얕은지 묻고, 얕으면 깊게 받는다. 실패 · 시간 초과 · 참도 거짓도 아닌 답은 던지지 않고 그 문구를 problem 으로 돌려준다 */
    private fun deepenIfShallow(): HistoryState {
        val answer = try {
            run("rev-parse", "--is-shallow-repository").trim()
        } catch (error: IllegalStateException) {
            return HistoryState(shallow = null, problem = error.message ?: error.toString())
        }
        return when (answer) {
            "false" -> HistoryState(shallow = false, problem = null)
            "true" -> try {
                run("fetch", "--unshallow", "origin", "main", timeout = deepenTimeout)
                historyAfterReceiving()
            } catch (error: IllegalStateException) {
                HistoryState(shallow = true, problem = withLeftLock(error.message ?: error.toString()))
            }
            else -> HistoryState(shallow = null, problem = "얕은지 알 수 없는 답(rev-parse --is-shallow-repository): ${answer.take(300)}")
        }
    }

    /**
     * 깊게 받기가 실패한 뒤 `.git/shallow.lock` 이 남아 있으면 그것을 글의 앞머리에 둔다(WARN 은 앞 300자만 싣는다).
     * 잠금은 지우지 않는다 — 같은 볼륨을 쓰는 다른 자리의 git 이 쥔 잠금일 수 있다
     */
    private fun withLeftLock(gitProblem: String): String {
        val lockFile = File(repoDir, ".git/shallow.lock")
        if (!lockFile.exists()) return gitProblem
        return "잠금 파일이 남아 있다(${lockFile.absolutePath}) — 다른 git 이 돌고 있지 않은지 확인한 뒤 지운다. $gitProblem"
    }

    /**
     * 받기가 성공한 뒤의 상태 — 원격이 얕은 사본이면 받기가 성공해도 git 의 얕은 표시(`.git/shallow`)가 남는다. 그때는 얕다고 드러낸다
     * (git 을 더 띄우지 않는다). `.git` 이 폴더가 아니면(작업 공간의 `gitdir:` 파일) 표시를 볼 수 없어 받기의 성공대로 얕지 않다고 둔다
     */
    private fun historyAfterReceiving(): HistoryState =
        if (File(repoDir, ".git/shallow").exists()) HistoryState(shallow = true, problem = STILL_SHALLOW)
        else HistoryState(shallow = false, problem = null)

    /** prev..HEAD의 md 변경 목록. shallow 경계 밖 prev면 ShaUnresolvable → 호출부가 full로 강등 (B7) */
    override fun changedMarkdown(prevSha: String, headSha: String): List<Pair<Char, String>> {
        val output = try {
            // core.quotepath=off — 한글 경로 8진수 이스케이프 차단 (실측)
            run("-c", "core.quotepath=off", "diff", "--name-status", "-M",
                "$prevSha..$headSha", "--", "*.md")
        } catch (error: IllegalStateException) {
            if (error.message?.contains("bad object") == true ||
                error.message?.contains("unknown revision") == true)
                throw ShaUnresolvableException("prev=$prevSha (shallow 경계 밖 추정)")
            else throw error
        }
        // 학습용 파일(PathGuard.isStudyFile)의 변경은 상태와 상관없이 지움 — 숨김이 뒤늦게 적용돼도 색인에 남은 글이 지워진다(다시 넣지 않는다).
        // 그 밖의 숨김(denylist docs·templates · 실습 폴더)은 색인·트리 입력에서 제외 (PathGuard.isHidden)
        return parseNameStatus(output).mapNotNull { (state, path) ->
            when {
                PathGuard.isStudyFile(path) -> 'D' to path
                PathGuard.isHidden(path) -> null
                else -> state to path
            }
        }
    }

    override fun allMarkdown(): List<String> = allMarkdownBeforeHiding().filter { !PathGuard.isHidden(it) }

    override fun allMarkdownBeforeHiding(): List<String> =
        run("-c", "core.quotepath=off", "ls-files", "*.md").lines().filter { it.isNotBlank() }

    override fun readFile(path: String): String = File(repoDir, path).readText()

    /** 요청 중의 읽기 — [requestTimeout] 안에 끝나지 않으면 장애(IllegalStateException) */
    override fun currentHead(): String = run("rev-parse", "HEAD", timeout = requestTimeout, grace = Duration.ZERO).trim()

    /** 요청 중의 읽기([requestTimeout] · 기다림 없이 끊음). 공개되는 글을 바꾸지 않은 커밋도 훑은 수([scanLimit])에는 든다 */
    override fun recentChanges(commitLimit: Int, scanLimit: Int, docLimit: Int): List<CommitChanges> {
        if (!hasCommits()) return emptyList()
        val output = readHistory(requestTimeout, "log", "-z", "--no-merges", "-n", scanLimit.toString(), "-M", "--name-status", "--format=$HISTORY_FORMAT", "HEAD")
        return parseHistory(output).mapNotNull { entry ->
            val docs = entry.changes.mapNotNull { change -> publicChange(change) }
            if (docs.isEmpty()) null
            else CommitChanges(entry.sha, entry.at, entry.title, docs.take(docLimit), maxOf(0, docs.size - docLimit))
        }.take(commitLimit)
    }

    /**
     * 요청 중의 읽기 — 존재 확인부터 log 까지 요청 전체가 [requestTimeout] 하나를 나눠 쓰고(기다림 없이 끊음), 한 자리를 쥔다.
     * 자리가 없으면 기다리지 않고 장애. 사용자 경로는 늘 `--` 뒤에 두고 pathspec 마법을 끈다(`--literal-pathspecs`)
     */
    override fun documentHistory(path: String, limit: Int): DocHistory {
        if (!historyReads.tryAcquire()) error("이력 읽기가 함께 ${historyReadConcurrency}개를 넘었다")
        try {
            val deadline = System.nanoTime() + requestTimeout.toNanos()
            /** 기한까지 남은 시간 — 다 됐으면 시간 초과의 장애 */
            fun remaining(): Duration {
                val left = deadline - System.nanoTime()
                if (left <= 0) error("git timeout(${requestTimeout.toMillis()}ms): 글 하나의 이력 $path")
                return Duration.ofNanos(left)
            }
            if (!hasCommits(remaining()) || !existsAtHead(path, remaining())) throw FileNotFoundException(path)
            val output = readHistory(remaining(), "log", "-z", "--no-merges", "--follow", "-M", "--name-status", "--format=$HISTORY_FORMAT", "HEAD", "--", path)
            val revisions = parseHistory(output).mapNotNull { entry ->
                // 그 판에서의 경로 = name-status 의 마지막 칸(옮겨졌으면 새 경로)
                val pathThen = entry.changes.lastOrNull()?.path ?: return@mapNotNull null
                if (isPublicDoc(pathThen)) DocRevision(entry.sha, entry.at, entry.title, pathThen) else null
            }
            return DocHistory(revisions.take(limit), maxOf(0, revisions.size - limit))
        } finally {
            historyReads.release()
        }
    }

    /** 커밋이 하나라도 있는가 — `rev-parse --verify -q` 가 1 이고 아무것도 내지 않을 때만 빈 저장소. 그 밖의 실패는 장애 */
    private fun hasCommits(timeout: Duration = requestTimeout): Boolean {
        val arguments = arrayOf("rev-parse", "--verify", "-q", "HEAD^{commit}")
        val (exitCode, output) = execute(arguments, repoDir, timeout, Duration.ZERO)
        if (exitCode == 0) return true
        if (exitCode == 1 && output.isBlank()) return false
        error("git 실패(${arguments.joinToString(" ")}): ${output.take(300)}")
    }

    /** 지금 판(HEAD)에 [path] 라는 파일이 있는가 — 폴더는 아니다 */
    private fun existsAtHead(path: String, timeout: Duration): Boolean =
        readHistory(timeout, "ls-tree", "-z", "HEAD", "--", path).split('\u0000').any { entry ->
            entry.substringAfter('\t', "") == path && entry.substringBefore('\t').split(' ').getOrNull(1) == "blob"
        }

    /** 이력 읽기의 git — pathspec 마법을 끄고, [timeout] 에서 기다림 없이 끊는다 */
    private fun readHistory(timeout: Duration, vararg arguments: String): String =
        run("--literal-pathspecs", *arguments, timeout = timeout, grace = Duration.ZERO)

    /** 바뀐 파일 하나를 공개되는 글의 변경으로 — 숨김 경계를 넘는 옮김은 더해짐 · 지워짐. 공개되는 글이 아니면 null */
    private fun publicChange(change: NameStatus): ChangedDoc? {
        val newPublic = isPublicDoc(change.path)
        val oldPublic = change.oldPath?.let { oldPath -> isPublicDoc(oldPath) } ?: false
        return when (change.status) {
            'A', 'C' -> if (newPublic) ChangedDoc(change.path, ChangeKind.ADDED) else null
            'D' -> if (newPublic) ChangedDoc(change.path, ChangeKind.DELETED) else null
            'R' -> when {
                oldPublic && newPublic -> ChangedDoc(change.path, ChangeKind.RENAMED, from = change.oldPath)
                newPublic -> ChangedDoc(change.path, ChangeKind.ADDED)
                oldPublic -> ChangedDoc(change.oldPath!!, ChangeKind.DELETED)
                else -> null
            }
            else -> if (newPublic) ChangedDoc(change.path, ChangeKind.MODIFIED) else null
        }
    }

    /**
     * 그 판의 그 파일(요청 중의 읽기 — [requestTimeout]). git 이 "그 판에 그 파일이 없다 · 그 판이 없다"고 답한 경우만
     * FileNotFoundException(없음 — 문서 주소는 404), 그 밖의 실패(시간 초과 · 저장소가 아님 · 깨진 객체)는 IllegalStateException(장애).
     * 판 표시는 커밋으로 묶어(`^{commit}`) 읽는다 — 폴더의 tree · 글의 blob id 를 판으로 주면 그 안의 숨김 글이 읽히기 때문이다.
     * 커밋이 아닌 객체는 git 이 "invalid object name" 으로 답해 없음이 되고, 주석 달린 태그는 가리키는 커밋으로 풀린다
     */
    override fun readFileAt(sha: String, path: String): String {
        val (exitCode, output) = execute(arrayOf("-c", "core.quotepath=off", "show", "$sha^{commit}:$path"), repoDir, requestTimeout, Duration.ZERO)
        if (exitCode == 0) return output
        if (NOT_FOUND_ANSWERS.any { answer -> answer.containsMatchIn(output) }) throw java.io.FileNotFoundException("$sha:$path")
        error("git 실패(show $sha:$path): ${output.take(300)}")
    }

    /**
     * 글 여럿을 `git cat-file --batch` 하나로 — 요청(`<판>^{commit}:<경로>` 한 줄씩)은 표준 입력으로 쓰고 답은 다른 스레드가 읽는다
     * (한 스레드에서 다 쓴 뒤 읽으면 두 파이프가 차서 서로 기다린다). 시간 제한은 둘이고 어느 쪽이든 넘으면 끊고
     * IllegalStateException — ① 글 하나: git 의 답을 기다리기 시작한 때부터 그 답을 다 읽을 때까지 [requestTimeout]([readFileAt] 처럼. 받은 글을 쓰는
     * [receive] 의 시간은 세지 않는다) ② 전체: git 을 띄운 때부터 [batchTimeout]([receive] 의 시간도 든다 — 글마다 조금씩 느린 git 이 끝없이 돌지 않게).
     * 답이 모자라거나 꼴이 다르거나 0 이 아닌 값으로 끝나도 IllegalStateException.
     * 파일(blob)이 아닌 답(없음 · 폴더)은 넘기지 않는다 — git 은 여기서 "그 판에 없음"과 "객체가 깨짐"을 똑같이 missing 이라 답한다.
     * 제어 글자가 든 경로는 한 줄로 물을 수 없어 묻지 않는다
     */
    override fun readFilesAt(sha: String, paths: List<String>, receive: (path: String, content: String) -> Unit) {
        val askedPaths = paths.filter { path -> path.none(Char::isISOControl) }
        if (askedPaths.isEmpty()) return
        val builder = ProcessBuilder(gitCommand, "cat-file", "--batch").directory(repoDir)
        builder.environment()["LC_ALL"] = "C"
        val process = builder.start()
        val batchDeadline = System.nanoTime() + batchTimeout.toNanos()
        // git 의 답을 기다리기 시작한 시각 — 받은 글을 쓰는 동안([receive])은 null(그 시간은 git 의 것이 아니다)
        val waitingSince = AtomicReference<Long?>(System.nanoTime())
        val failure = AtomicReference<Throwable?>()
        val errorText = AtomicReference("")
        fun startThread(name: String, work: () -> Unit): Thread = Thread.ofPlatform().daemon().name(name).start(work)
        fun batchLeft(): Long = maxOf(0L, batchDeadline - System.nanoTime())
        // 글을 쓰는 동안에는 글 하나의 제한이 다 되지 않는다 — 다음 답을 기다리기 시작해도 그때부터 [requestTimeout] 이라 그만큼 뒤에 다시 보면 된다
        fun answerLeft(): Long = waitingSince.get()?.let { since -> maxOf(0L, since + requestTimeout.toNanos() - System.nanoTime()) } ?: requestTimeout.toNanos()
        fun left(): Duration = Duration.ofNanos(minOf(batchLeft(), answerLeft()))
        fun timeout(): Nothing =
            if (batchLeft() == 0L) error("git timeout(전체 ${batchTimeout.toMillis()}ms): cat-file --batch")
            else error("git timeout(${requestTimeout.toMillis()}ms): cat-file --batch")
        var finished = false
        try {
            // git 이 먼저 끝나면 쓰기가 실패한다 — 그 까닭은 모자란 답과 종료 코드로 드러난다
            startThread("git-batch-write") {
                runCatching { process.outputStream.bufferedWriter().use { writer -> askedPaths.forEach { path -> writer.write("$sha^{commit}:$path\n") } } }
            }
            val errorReader = startThread("git-batch-error") { runCatching { errorText.set(process.errorStream.bufferedReader().readText()) } }
            val reader = startThread("git-batch-read") {
                try {
                    val answers = process.inputStream.buffered()
                    askedPaths.forEach { path ->
                        val content = readBatchAnswer(answers)
                        waitingSince.set(null)
                        if (content != null) receive(path, content)
                        waitingSince.set(System.nanoTime())
                    }
                    check(answers.read() == -1) { "물은 것보다 답이 많다" }
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }
            while (!reader.join(left())) if (left().isZero) timeout()
            failure.get()?.let { error ->
                errorReader.join(Duration.ofMillis(200))     // 까닭(표준 오류)을 싣는다 — 아직 도는 git 이면 기다리지 않는다
                throw IllegalStateException("git 실패(cat-file --batch): ${error.message} ${errorText.get().take(300)}", error)
            }
            if (!process.waitFor(maxOf(1L, left().toMillis()), TimeUnit.MILLISECONDS)) timeout()
            errorReader.join(Duration.ofMillis(200))
            check(process.exitValue() == 0) { "git 실패(cat-file --batch): ${errorText.get().take(300)}" }
            finished = true
        } finally {
            // 스레드를 띄우지 못함 · 시간 초과 · 실패 · 기다리다 중단된 모든 길에서 프로세스와 그 아래를 끝낸다 — 파이프가 닫혀 스레드도 풀린다
            if (!finished) stop(process, Duration.ZERO)
        }
    }

    private fun run(vararg arguments: String, workDir: File = repoDir, timeout: Duration = syncTimeout, grace: Duration = terminationGrace): String {
        val (exitCode, output) = execute(arguments, workDir, timeout, grace)
        check(exitCode == 0) { "git 실패(${arguments.joinToString(" ")}): ${output.take(300)}" }
        return output
    }

    /**
     * git 을 돌려 (종료 코드, 표준 출력 + 표준 오류)를 돌려준다. [timeout] 을 넘으면 그 프로세스와 그 아래 프로세스를 [stop] 으로 끝내고
     * IllegalStateException. [grace] 가 0 이면(요청 중의 읽기) 기다리지 않고 곧바로 강제로 끊는다
     */
    private fun execute(arguments: Array<out String>, workDir: File, timeout: Duration, grace: Duration): Pair<Int, String> {
        val builder = ProcessBuilder(gitCommand, *arguments).directory(workDir).redirectErrorStream(true)
        // git 의 답을 영어로 고정한다 — "없음"을 그 문구로 가른다(로케일이 한국어면 문구가 바뀐다)
        builder.environment()["LC_ALL"] = "C"
        val process = builder.start()
        // 출력 소비를 별도 스레드로 — 프로세스 행 시 readText가 waitFor 이전에 무한 블록하는 것 방지 (B8)
        val outputBuffer = StringBuilder()
        val reader = Thread { process.inputStream.bufferedReader().forEachLine { outputBuffer.appendLine(it) } }
        reader.start()
        if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
            // 아래 프로세스가 출력을 쥐고 있으면 읽기 스레드가 풀리지 않는다 — 함께 끝낸다
            stop(process, grace)
            reader.join(2000)
            error("git timeout(${timeout.toMillis()}ms): ${arguments.joinToString(" ")}")
        }
        reader.join(5000)
        return process.exitValue() to outputBuffer.toString()
    }

    /**
     * 시간 초과한 git 과 그 아래 프로세스를 끝낸다 — 먼저 종료 신호(SIGTERM)를 보내 git 이 잠금(`.git/shallow.lock` 등)을 스스로 지우게 하고,
     * [grace] 안에 끝나지 않은 것만 강제로 끊는다. 아래 프로세스의 목록은 신호 전에 잡는다(git 이 먼저 끝나면 목록에서 사라진다)
     */
    private fun stop(process: Process, grace: Duration) {
        val processes = process.descendants().toList() + process.toHandle()
        if (!grace.isZero) {
            processes.forEach { handle -> handle.destroy() }
            val deadline = System.nanoTime() + grace.toNanos()
            while (processes.any { handle -> isRunning(handle) } && System.nanoTime() < deadline) Thread.sleep(50)
        }
        processes.filter { handle -> isRunning(handle) }.forEach { handle -> handle.destroyForcibly() }
    }

    /**
     * 아직 도는가 — 거둬지지 않은 좀비(`/proc/<pid>/stat` 의 상태 Z)는 끝난 것으로 본다. 컨테이너의 PID 1 이 java 면
     * git 이 끝난 뒤 고아가 된 아래 프로세스가 거둬지지 않아 [ProcessHandle.isAlive] 가 참으로 남는다. `/proc` 이 없으면 isAlive 그대로
     */
    private fun isRunning(handle: ProcessHandle): Boolean {
        if (!handle.isAlive) return false
        val stat = try { File("/proc/${handle.pid()}/stat").readText() } catch (_: Exception) { return handle.isAlive }
        return stat.substringAfterLast(")").trim().firstOrNull() != 'Z'
    }

    companion object {
        private val logger = org.slf4j.LoggerFactory.getLogger(GitRepository::class.java)

        /** 실습용 읽기가 받는 판 · 객체 ID 의 꼴 — 전체 SHA-1(40자 소문자 16진) */
        private val OBJECT_ID = Regex("[0-9a-f]{40}")

        /** 요청 중의 git 읽기의 기본 시간 제한(명세 23) */
        val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(5)
        /** 글 여럿을 한 번에 읽는 전체의 기본 상한 — 실제 글 약 3,600개가 부하 중(load 약 10) 2.6 ~ 2.8초(2026-12-23 개발 PC)라 스무 배쯤 */
        val BATCH_TIMEOUT: Duration = Duration.ofSeconds(60)
        /** 내용 동기화 · 목록 명령의 기본 시간 제한(명령마다 — 첫 깊게 받기도 이 안에 든다) */
        private val SYNC_TIMEOUT: Duration = Duration.ofSeconds(120)
        /** 깊게 받기의 기본 시간 제한 */
        val DEEPEN_TIMEOUT: Duration = Duration.ofSeconds(300)
        /** 종료 신호 뒤 강제로 끊기 전까지의 기본 기다림 */
        val TERMINATION_GRACE: Duration = Duration.ofSeconds(5)
        /** 글 하나의 이력 읽기를 함께 띄우는 기본 상한 */
        const val HISTORY_READ_CONCURRENCY = 4
        /** 깊게 받기의 시간 제한(초)을 바꾸는 환경 변수 */
        private const val DEEPEN_TIMEOUT_VARIABLE = "STUDY_NOTE_DEEPEN_TIMEOUT_SECONDS"

        /** [DEEPEN_TIMEOUT_VARIABLE] 의 값 — 없으면 기본값, 양의 정수가 아니면 기본값을 쓰고 WARN 한 줄(뜨는 것을 막지 않는다) */
        private fun deepenTimeoutFromEnvironment(): Duration {
            val value = System.getenv(DEEPEN_TIMEOUT_VARIABLE) ?: return DEEPEN_TIMEOUT
            val seconds = value.trim().toLongOrNull()
            if (seconds == null || seconds <= 0) {
                logger.warn("$DEEPEN_TIMEOUT_VARIABLE='$value' 은 양의 정수가 아니다 — 기본 ${DEEPEN_TIMEOUT.seconds}초를 쓴다")
                return DEEPEN_TIMEOUT
            }
            return Duration.ofSeconds(seconds)
        }
        /** 받기가 성공했는데 얕은 표시가 남은 때의 problem — 다음 동기화에서 다시 깊게 받기를 시도한다 */
        private const val STILL_SHALLOW = "받기는 끝났으나 저장소가 아직 얕다(.git/shallow 가 남음 — 원격이 얕은 사본일 수 있다). 다음 동기화에서 다시 깊게 받는다"

        /** `git show <판>:<경로>` 의 "없음" 답(C 로케일) — 그 판에 그 파일이 없음 · 작업 트리에만 있음 · 그 판이 없음 */
        private val NOT_FOUND_ANSWERS = listOf(
            Regex("""fatal: path '.*' does not exist in '"""),
            Regex("""fatal: path '.*' exists on disk, but not in '"""),
            Regex("""fatal: invalid object name '"""),
        )

        /** `cat-file --batch` 의 머리 줄 — `<객체 ID> <종류> <바이트 수>` */
        private val BATCH_HEAD = Regex("[0-9a-f]{40,64} ([a-z]+) ([0-9]+)")
        /** 몸이 없는 답 — 물은 줄(또는 객체 ID) 뒤에 이 낱말 */
        private val BATCH_WITHOUT_BODY = listOf(" missing", " ambiguous", " submodule")

        /**
         * `cat-file --batch` 의 답 하나 — 머리 줄, 그 바이트 수만큼의 몸, 줄바꿈 하나. 파일(blob)이면 글, 몸이 없거나 파일이 아니면 null.
         * 중간에 끊겼거나 모르는 꼴이면 IllegalStateException(그 뒤의 답을 다른 글로 읽지 않는다)
         */
        private fun readBatchAnswer(answers: BufferedInputStream): String? {
            val headBytes = ByteArrayOutputStream()
            while (true) {
                val next = answers.read()
                check(next != -1) { "답이 중간에 끊겼다" }
                if (next == '\n'.code) break
                headBytes.write(next)
            }
            val head = headBytes.toString(Charsets.UTF_8)
            val (type, size) = BATCH_HEAD.matchEntire(head)?.destructured ?: run {
                check(BATCH_WITHOUT_BODY.any(head::endsWith)) { "답의 머리를 읽지 못했다: ${head.take(120)}" }
                return null
            }
            val byteCount = checkNotNull(size.toIntOrNull()) { "글이 너무 크다: ${head.take(120)}" }
            val body = answers.readNBytes(byteCount)
            check(body.size == byteCount && answers.read() == '\n'.code) { "답의 몸이 머리의 크기와 다르다: ${head.take(120)}" }
            if (type != "blob") return null
            // 줄 끝을 [execute] 와 같게 — 줄마다 \n 하나(CRLF · 끝에 줄바꿈이 없는 글)
            return buildString { body.inputStream().bufferedReader().forEachLine { line -> appendLine(line) } }
        }

        /** 이력 읽기의 커밋 머리 — 커밋마다 기록 구분 문자(0x1e)로 시작하고 sha · 커밋 시각 · 제목 한 줄을 NUL 로 가른다(본문 · 글쓴이는 읽지 않는다) */
        private const val HISTORY_FORMAT = "%x1e%H%x00%cI%x00%s"

        /** 공개되는 글 — `.md` 이고 숨김(숨김 폴더 · 실습 폴더) 밖 */
        private fun isPublicDoc(path: String): Boolean = path.endsWith(".md") && !PathGuard.isHidden(path)

        /** 바뀐 파일 하나 — [path] 는 마지막 칸(옮김 · 복사면 새 경로), [oldPath] 는 옮김 · 복사의 옛 경로 */
        private data class NameStatus(val status: Char, val path: String, val oldPath: String?)

        private class HistoryEntry(val sha: String, val at: String, val title: String, val changes: List<NameStatus>)

        /** 커밋의 머리 토큰 — 기록 구분 문자(0x1e) 뒤의 sha */
        private val COMMIT_HEAD = Regex("^\u001e([0-9a-f]{40})$")
        /** name-status 의 상태 토큰 — A · M · D · T · R100 · C075 … */
        private val CHANGE_STATUS = Regex("^[A-Z][0-9]*$")

        /**
         * `log -z --name-status --format=[HISTORY_FORMAT]` 의 출력 — 커밋마다 `0x1e sha NUL 시각 NUL 제목 NUL`, 바뀐 파일이 있으면
         * 줄바꿈 하나 뒤에 `상태 NUL 경로 NUL`(옮김 · 복사는 `상태 NUL 옛 경로 NUL 새 경로 NUL`). 경로는 따옴표로 감싸지지 않는다.
         * NUL 로 나눈 토큰을 차례로 읽는다 — 머리 · 시각 · 제목 · 경로는 자리로 읽고(제목의 글자에 기대지 않는다), 그 밖의 토큰은
         * 상태 꼴이거나 다음 커밋의 머리여야 한다. 둘 다 아니면 조용히 건너뛰지 않고 장애(IllegalStateException)
         */
        private fun parseHistory(output: String): List<HistoryEntry> {
            val tokens = output.split('\u0000')
            val entries = mutableListOf<HistoryEntry>()
            var index = 0
            fun tokenAt(position: Int): String =
                tokens.getOrNull(position) ?: error("이력 출력이 중간에 끊겼다(토큰 $position)")
            while (index < tokens.size) {
                val head = tokens[index].trimStart('\n')
                if (head.isEmpty()) { index++; continue }
                val sha = COMMIT_HEAD.matchEntire(head)?.groupValues?.get(1)
                    ?: error("이력 출력의 커밋 머리를 읽지 못했다: ${head.take(80)}")
                val at = tokenAt(index + 1)
                val title = tokenAt(index + 2)
                index += 3
                val changes = mutableListOf<NameStatus>()
                while (index < tokens.size) {
                    val status = tokens[index].trimStart('\n')
                    if (status.isEmpty()) { index++; continue }
                    if (!CHANGE_STATUS.matches(status)) break
                    if (status[0] == 'R' || status[0] == 'C') {
                        changes += NameStatus(status[0], tokenAt(index + 2), oldPath = tokenAt(index + 1))
                        index += 3
                    } else {
                        changes += NameStatus(status[0], tokenAt(index + 1), oldPath = null)
                        index += 2
                    }
                }
                entries += HistoryEntry(sha, at, title, changes)
            }
            return entries
        }

        /** --name-status 출력 파싱 (순수 함수 — 테스트 이음새, B9). R은 D(구)+A(신)로 분해 */
        fun parseNameStatus(output: String): List<Pair<Char, String>> =
            output.lines().filter { it.isNotBlank() }.flatMap { line ->
                val parts = line.split("\t")
                when {
                    parts[0].startsWith("R") && parts.size >= 3 -> listOf('D' to parts[1], 'A' to parts[2])
                    parts.size >= 2 -> listOf(parts[0][0] to parts[1])
                    else -> emptyList()
                }
            }
    }
}
