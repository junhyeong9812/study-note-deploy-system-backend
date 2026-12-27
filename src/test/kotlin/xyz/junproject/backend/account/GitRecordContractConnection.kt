package xyz.junproject.backend.account

import com.sun.net.httpserver.HttpHandler
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/*
 * 깃 저장의 시험이 구현에 닿는 자리는 이 파일 하나다. 시험은 구현의 클래스를 모른다 — 구현이 이 파일의 전제와 다르면 여기만 고친다.
 */

/** 계약의 글만으로 하나로 정해지지 않는 것 — 시험이 고른 뜻. 다른 뜻으로 정해지면 이 값만 바꾼다 */
object GitRecordContractReading {
    /** 지금 글에 없는 질문의 "질문의 글 자리" — 인용하지 않은 한 줄로 읽었다 */
    const val GONE_QUESTION = "지금 글에는 없는 질문입니다."
    /** 질문의 글 — 쪼갠 질문의 글 그대로(번호 `1. ` 도 든다)로 읽었다 */
    fun questionText(splitText: String): String = splitText
    /** 저장소의 이름 — `이름` 과 `주인/이름` 가운데 어느 쪽이든 받는다 */
    fun isNameOf(shown: Any?, owner: String, name: String): Boolean = shown == name || shown == "$owner/$name"
}

/** 켜진 깃 저장의 환경 변수와 App 의 열쇠 */
object GitRecordContractSettings {
    const val SLUG = "study-record-test"
    /** 저장하는 GitHub App 의 것 — 로그인의 `GITHUB_OAUTH_CLIENT_ID`(`client-id`)와 일부러 다르다 */
    const val CLIENT_ID = "Iv1.App_Client-MARKER"
    val APP_KEYS: KeyPair by lazy { rsa(2048) }
    /** PKCS#8 DER 의 한 줄 base64 */
    val PRIVATE_KEY: String by lazy { encoded(APP_KEYS) }
    val ON: Map<String, String> by lazy { SignupApplication.LOGIN + mapOf("GITHUB_APP_PRIVATE_KEY" to PRIVATE_KEY, "GITHUB_APP_CLIENT_ID" to CLIENT_ID, "GITHUB_APP_SLUG" to SLUG) }

    fun rsa(bits: Int): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(bits) }.generateKeyPair()
    fun encoded(keys: KeyPair): String = Base64.getEncoder().encodeToString(keys.private.encoded)
}

/**
 * 앱이 부르는 `https://api.github.com` 을 가짜로 돌린다 — 앱의 코드를 만지지 않는다.
 * 전제: 구현이 JDK 의 HttpClient(또는 그 위의 것)를 쓰고 프록시와 TLS 를 따로 정하지 않는다. 그러면 [ProxySelector] 와 [SSLContext] 의 기본값을 따른다.
 * 앱을 띄우기 **전에** 연다(클라이언트가 만들어질 때의 기본값을 쥔다). 연 동안 기본 TLS 는 시험의 인증서만 믿으므로, 전제가 틀려 진짜 GitHub 으로 나가려 해도
 * 요청을 보내기 전에 TLS 에서 끊긴다.
 * 전제가 다르면(예: 주소를 생성자로 받음) [open] 이 돌려주는 [Opened.address] 를 구현에 넣는 코드로 바꾼다.
 */
object GitRecordContractConnection {
    private const val API_HOST = "api.github.com"
    private val INTERCEPTED = Regex("(.+\\.)?github\\.com|(.+\\.)?githubusercontent\\.com|(.+\\.)?example")
    private const val STORE_PASSWORD = "test-only"

    /** 시험의 인증서 — 실행할 때마다 JDK 의 keytool 로 새로 만들어 저장소에 열쇠를 두지 않는다 */
    private val certificates: KeyStore by lazy {
        val folder = Files.createTempDirectory("git-record-certificate")
        val file = folder.resolve("store.p12")
        try {
            val process = ProcessBuilder("${System.getProperty("java.home")}/bin/keytool", "-genkeypair", "-alias", "api", "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=$API_HOST", "-ext", "SAN=dns:$API_HOST", "-startdate", "-1d", "-validity", "30", "-storetype", "PKCS12",
                "-keystore", file.toString(), "-storepass", STORE_PASSWORD).redirectErrorStream(true).start()
            val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
            check(process.waitFor() == 0) { "keytool 이 인증서를 만들지 못했다: $output" }
            KeyStore.getInstance("PKCS12").apply { Files.newInputStream(file).use { load(it, STORE_PASSWORD.toCharArray()) } }
        } finally {
            Files.deleteIfExists(file)
            Files.deleteIfExists(folder)
        }
    }

    private val tls: SSLContext by lazy {
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(certificates, STORE_PASSWORD.toCharArray()) }
        val trusted = KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("api", certificates.getCertificate("api")) }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trusted) }
        SSLContext.getInstance("TLS").apply { init(keys.keyManagers, trust.trustManagers, null) }
    }

    class Opened internal constructor(private val server: HttpsServer, private val tunnel: Tunnel, private val restore: () -> Unit) : AutoCloseable {
        val address: String = "https://$API_HOST"
        /** 앱이 닿으려 한 바깥의 호스트 — 가짜가 아닌 곳이면 닿지 못하고 여기에 남는다 */
        val hosts: List<String> get() = tunnel.hosts
        override fun close() { restore(); tunnel.close(); server.stop(0) }
    }

    fun open(handler: HttpHandler): Opened {
        val server = HttpsServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 64).apply {
            httpsConfigurator = HttpsConfigurator(tls)
            executor = Executors.newCachedThreadPool { work -> Thread(work, "contract-github").apply { isDaemon = true } }
            createContext("/", handler)
            start()
        }
        val tunnel = Tunnel(API_HOST, server.address)
        val previousSelector = ProxySelector.getDefault()
        val previousTls = SSLContext.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> =
                if (INTERCEPTED.matches(uri.host ?: "")) listOf(Proxy(Proxy.Type.HTTP, tunnel.address)) else previousSelector?.select(uri) ?: listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI, address: SocketAddress, failure: java.io.IOException) = Unit
        })
        SSLContext.setDefault(tls)
        return Opened(server, tunnel) { ProxySelector.setDefault(previousSelector); SSLContext.setDefault(previousTls) }
    }

    /** `CONNECT` 만 아는 프록시 — [host] 는 [target] 으로 잇고 그 밖은 잇지 않는다 */
    internal class Tunnel(private val host: String, private val target: InetSocketAddress) : AutoCloseable {
        val hosts = CopyOnWriteArrayList<String>()
        private val listener = ServerSocket(0, 64, InetAddress.getLoopbackAddress())
        private val threads = Executors.newCachedThreadPool { work -> Thread(work, "contract-tunnel").apply { isDaemon = true } }
        val address = InetSocketAddress(InetAddress.getLoopbackAddress(), listener.localPort)

        init {
            threads.execute { while (!listener.isClosed) { val socket = try { listener.accept() } catch (_: Exception) { break }; threads.execute { serve(socket) } } }
        }

        private fun headOf(input: InputStream): String = buildString {
            while (!endsWith("\r\n\r\n")) { val next = input.read(); if (next < 0 || length > 16_384) return@buildString; append(next.toChar()) }
        }

        private fun serve(client: Socket) {
            client.use {
                val asked = headOf(client.getInputStream()).lineSequence().first().split(' ')
                val askedHost = asked.getOrElse(1) { "" }.substringBeforeLast(':')
                hosts += askedHost
                if (asked[0] != "CONNECT" || askedHost != host) {
                    client.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    return
                }
                Socket(target.address, target.port).use { server ->
                    client.tcpNoDelay = true; server.tcpNoDelay = true
                    client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                    val back = threads.submit { runCatching { server.getInputStream().transferTo(client.getOutputStream()) }; runCatching { client.shutdownOutput() } }
                    runCatching { client.getInputStream().transferTo(server.getOutputStream()) }
                    runCatching { server.shutdownOutput() }
                    runCatching { back.get(5, TimeUnit.SECONDS) }
                }
            }
        }

        override fun close() { listener.close(); threads.shutdownNow() }
    }
}
