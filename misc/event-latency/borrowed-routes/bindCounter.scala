package bench

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.stream.Materializer
import scala.concurrent.{ExecutionContext, Future}
import spoonbill.pekko.*
import spoonbill.server.SpoonbillServiceConfig
import spoonbill.state.javaSerialization.*

def bindCounter(port: Int, config: SpoonbillServiceConfig[Future, Counter, Any])(wrap: Route => Route)(using
  system: ActorSystem, materializer: Materializer, ec: ExecutionContext
): Future[Http.ServerBinding] =
  Http().newServerAt("127.0.0.1", port).bindFlow(wrap(pekkoHttpService(config).apply(PekkoHttpServerConfig())))
