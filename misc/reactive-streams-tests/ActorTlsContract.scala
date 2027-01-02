package spoonbill.reactivestreams

import java.net.{Socket, SocketException}
import java.nio.charset.StandardCharsets.US_ASCII
import java.security.KeyStore
import javax.net.ssl.{KeyManagerFactory, SSLContext, SSLEngine, SSLSocket, TrustManagerFactory}
import org.scalatest.funsuite.AnyFunSuite
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.server.ActorHttpBinding

/** The real HTTP/1 listener must wait for encrypted output too. */
abstract class ActorTlsContract extends AnyFunSuite {
  protected trait Application {
    def start(): Future[ActorHttpBinding]
    def stop(): Future[?]
  }

  protected def application(engine: () => SSLEngine, payload: Array[Byte]): Application
  private def await[A](future: Future[A]): A = Await.result(future, 20.seconds)

  private lazy val tls = {
    val password = "spoonbill-test-only".toCharArray
    val store = KeyStore.getInstance("PKCS12")
    Using.resource(getClass.getResourceAsStream("/tls/localhost.p12"))(store.load(_, password))
    val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
    keys.init(store, password)
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    trust.init(store)
    val context = SSLContext.getInstance("TLS")
    context.init(keys.getKeyManagers, trust.getTrustManagers, null)
    context
  }

  private def engine(): SSLEngine = {
    val engine = tls.createSSLEngine()
    engine.setUseClientMode(false)
    engine
  }

  test("drain a TLS reply before the application terminates its actor system") {
    val content = Array.tabulate[Byte](16 * 1024 * 1024)(_.toByte)
    val app = application(() => engine(), content)
    try {
      val binding = await(app.start())
      val client = tls.getSocketFactory.createSocket("127.0.0.1", binding.localAddress.getPort).asInstanceOf[SSLSocket]
      Using.resource(client) { socket =>
        socket.setSoTimeout(15000)
        val settings = socket.getSSLParameters
        settings.setEndpointIdentificationAlgorithm("HTTPS")
        socket.setSSLParameters(settings)
        socket.startHandshake()
        socket.getOutputStream.write("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(US_ASCII))
        socket.getOutputStream.flush()
        val input = socket.getInputStream
        val headers = new StringBuilder
        while (!headers.endsWith("\r\n\r\n") && headers.length < 8192) {
          val next = input.read()
          assert(next != -1)
          headers.append(next.toChar)
        }
        assert(headers.startsWith("HTTP/1.1 200"))
        assert(headers.toString.contains(s"Content-Length: ${content.length}\r\n"))
        val stopping = binding.terminate(12.seconds)
        val terminated = stopping.flatMap(_ => app.stop())(scala.concurrent.ExecutionContext.global)
        assert(input.readNBytes(content.length).sameElements(content))
        await(terminated)
        await(binding.whenTerminated)
      }
    } finally await(app.stop())
  }

  test("an HTTP/1 listener refuses a TLS engine advertising HTTP/2") {
    val configured = Promise[Unit]()
    val app = application(() => {
      val server = engine()
      val params = server.getSSLParameters
      params.setApplicationProtocols(Array("h2", "http/1.1"))
      server.setSSLParameters(params)
      configured.success(())
      server
    }, Array[Byte](1))
    try {
      val binding = await(app.start())
      val client = tls.getSocketFactory.createSocket().asInstanceOf[SSLSocket]
      Using.resource(client) { socket =>
        socket.setSoTimeout(5000)
        val params = socket.getSSLParameters
        params.setApplicationProtocols(Array("h2", "http/1.1"))
        socket.setSSLParameters(params)
        // The server rejects the engine before reading any bytes. Its
        // reset can reach the client before connect itself returns.
        val failure = intercept[java.io.IOException] {
          socket.connect(binding.localAddress, 5000)
          socket.startHandshake()
        }
        await(configured.future)
        assert(!failure.isInstanceOf[java.net.SocketTimeoutException])
        await(binding.terminate(3.seconds))
      }
    } finally await(app.stop())
  }

  for (partial <- Seq(false, true)) test(s"drain closes unfinished TLS setup without a forced timeout (partial=$partial)") {
    val started = Promise[Unit]()
    val app = application(() => { val server = engine(); started.trySuccess(()); server }, Array[Byte](1))
    try {
      val binding = await(app.start())
      Using.resource(new Socket("127.0.0.1", binding.localAddress.getPort)) { socket =>
        socket.setSoTimeout(5000)
        await(started.future)
        // An incomplete ClientHello cannot reach the HTTP request parser.
        if (partial) socket.getOutputStream.write(Array[Byte](22, 3, 3, 0, 100, 1))
        await(binding.terminate(5.seconds))
        await(binding.whenTerminated)
        try assert(socket.getInputStream.read() == -1)
        catch { case _: SocketException => () } // Unread handshake input can cause a reset.
      }
    } finally await(app.stop())
  }
}
