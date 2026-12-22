package spoonbill.pekko

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.stream.Materializer
import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration.*
import spoonbill.server.ManagedHttpRoutes

private[pekko] object TestHttpServer {
  def withPort[A](handle: ManagedHttpRoutes[PekkoHttpService], timeout: FiniteDuration, host: String = "127.0.0.1")(
    check: Int => A
  )(implicit system: ActorSystem, materializer: Materializer, ec: ExecutionContext): A =
    try {
      Await.result(handle.started, timeout)
      require(handle.isReady)
      val route = handle.routes(PekkoHttpServerConfig())
      val binding = Await.result(Http().newServerAt(host, 0).bind(route), timeout)
      try check(binding.localAddress.getPort)
      finally Await.result(binding.terminate(2.seconds), timeout)
    } finally {
      handle.close()
      Await.result(handle.termination, timeout)
    }
}
