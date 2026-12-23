package bench

import org.apache.pekko.actor.{ActorSystem, CoordinatedShutdown}
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.stream.Materializer
import scala.concurrent.{ExecutionContext, Future}
import spoonbill.pekko.*
import spoonbill.server.SpoonbillServiceConfig
import spoonbill.state.javaSerialization.*

def bindCounter(port: Int, config: SpoonbillServiceConfig[Future, Counter, Any])(wrap: Route => Route)(using
  system: ActorSystem, materializer: Materializer, ec: ExecutionContext
): Future[Http.ServerBinding] = {
  val handle = pekkoHttpService(config)
  def stop(): Future[Unit] = {
    handle.close()
    handle.termination
  }
  val binding = try {
    val shutdown = CoordinatedShutdown(system)
    shutdown.addTask(CoordinatedShutdown.PhaseServiceUnbind, "close-benchmark-routes") { () =>
      stop().map(_ => org.apache.pekko.Done)(ExecutionContext.parasitic)
    }
    handle.started.flatMap { _ =>
      require(handle.isReady && shutdown.shutdownReason().isEmpty)
      Http().newServerAt("127.0.0.1", port).bindFlow(wrap(handle.routes(PekkoHttpServerConfig())))
    }
  } catch {
    case scala.util.control.NonFatal(error) => Future.failed(error)
  }
  binding.failed.foreach { error =>
    system.log.error(error, "Unable to bind benchmark server")
    stop()
    system.terminate()
  }(ExecutionContext.parasitic)
  binding
}
