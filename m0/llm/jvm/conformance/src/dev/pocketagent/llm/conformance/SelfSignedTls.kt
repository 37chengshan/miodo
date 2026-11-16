package dev.pocketagent.llm.conformance

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ServerSocketFactory
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory

/**
 * Fresh self-signed server material for the `server: "https_self_signed"` case.
 *
 * Deliberately uses the JDK's own `keytool` instead of `okhttp-tls`: the shared runner is
 * compiled by every consumer build, and adding a test dependency to `okhttp-tls` here would
 * force every consumer (including the hand-written OkHttp spike) to change its build file.
 * The observable behaviour is the same: MockWebServer serves HTTPS with a certificate the
 * platform default trust store does not trust.
 */
internal object SelfSignedTls {

    fun serverSocketFactory(): SSLSocketFactory {
        val directory = Files.createTempDirectory("m0-tls-").toFile()
        try {
            val store = File(directory, "server.p12")
            val executable = File(File(System.getProperty("java.home"), "bin"), executableName())
            check(executable.isFile) { "keytool not found at $executable" }
            val password = "changeit"
            val process = ProcessBuilder(
                executable.path,
                "-genkeypair",
                "-alias", "server",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "2",
                "-dname", "CN=localhost",
                "-ext", "SAN=IP:127.0.0.1,DNS:localhost",
                "-storetype", "PKCS12",
                "-keystore", store.path,
                "-storepass", password,
                "-keypass", password,
                "-noprompt",
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor() == 0) { "keytool failed to create a self-signed certificate: $output" }

            val keyStore = KeyStore.getInstance("PKCS12")
            store.inputStream().use { keyStore.load(it, password.toCharArray()) }
            val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            keyManagers.init(keyStore, password.toCharArray())
            val context = SSLContext.getInstance("TLS")
            context.init(keyManagers.keyManagers, null, null)
            return context.socketFactory as SSLSocketFactory
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun executableName(): String =
        if (System.getProperty("os.name").lowercase().contains("win")) "keytool.exe" else "keytool"
}

/**
 * Counts accepted TCP connections, which is how the runner observes client-side transport
 * attempts when the TLS handshake fails before any HTTP request can be parsed.
 */
internal class CountingServerSocketFactory(
    private val delegate: ServerSocketFactory,
    private val acceptedConnections: AtomicInteger,
) : ServerSocketFactory() {
    override fun createServerSocket(): ServerSocket = wrap(delegate.createServerSocket())
    override fun createServerSocket(port: Int): ServerSocket = wrap(delegate.createServerSocket(port))
    override fun createServerSocket(port: Int, backlog: Int): ServerSocket =
        wrap(delegate.createServerSocket(port, backlog))
    override fun createServerSocket(port: Int, backlog: Int, ifAddress: InetAddress): ServerSocket =
        wrap(delegate.createServerSocket(port, backlog, ifAddress))

    private fun wrap(socket: ServerSocket): ServerSocket =
        CountingServerSocket(socket, acceptedConnections)
}

private class CountingServerSocket(
    private val delegate: ServerSocket,
    private val acceptedConnections: AtomicInteger,
) : ServerSocket() {
    override fun accept(): Socket {
        val socket = delegate.accept()
        acceptedConnections.incrementAndGet()
        return socket
    }

    override fun bind(endpoint: SocketAddress?, backlog: Int) = delegate.bind(endpoint, backlog)
    override fun close() {
        try {
            delegate.close()
        } finally {
            super.close()
        }
    }

    override fun isBound(): Boolean = delegate.isBound
    override fun getLocalPort(): Int = delegate.localPort
    override fun getLocalSocketAddress(): SocketAddress? = delegate.localSocketAddress
    override fun getInetAddress(): InetAddress? = delegate.inetAddress
    override fun setReuseAddress(on: Boolean) = delegate.setReuseAddress(on)
    override fun getReuseAddress(): Boolean = delegate.reuseAddress
    override fun setSoTimeout(timeout: Int) {
        delegate.soTimeout = timeout
    }
    override fun getSoTimeout(): Int = delegate.soTimeout
}
