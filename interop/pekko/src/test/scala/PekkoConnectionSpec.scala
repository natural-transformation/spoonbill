package spoonbill.pekko

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.model.{AttributeKeys, ContentTypes, HttpEntity, HttpResponse, StatusCodes}
import org.apache.pekko.http.scaladsl.server.Directives.*
import org.apache.pekko.http.scaladsl.server.Route
import com.typesafe.config.ConfigFactory
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Try
import spoonbill.reactivestreams.ActorConnectionContract
import spoonbill.server.{ActorHttpBinding, ManagedSpoonbillService, SpoonbillServiceConfig, StateLoader}
import spoonbill.server.internal.services.HttpConnection.Invocation

final class PekkoConnectionSpec extends ActorConnectionContract {
  protected def run(
    service: ManagedSpoonbillService[Future],
    settings: String,
    strict: Option[Array[Byte]],
    budget: Option[Int]
  )(check: (ActorHttpBinding, () => Future[?]) => Unit): Unit = {
    val config = ConfigFactory.parseString(s"pekko.http.server { $settings }").withFallback(ConfigFactory.load())
    given system: ActorSystem = ActorSystem("connection", config)
    given ExecutionContext = system.dispatcher
    val routes = managedPekkoHttpService(SpoonbillServiceConfig[Future, Int, Unit](
      stateLoader = StateLoader.default(0)
    ))(_ => service)
    try {
      val hosted = new PekkoHttpService {
        def apply(config: PekkoHttpServerConfig) = routes.routes(config)
        override private[pekko] def prepare(config: PekkoHttpServerConfig): Invocation => Route = {
          val actual = routes.routes.prepare(config)
          call => strict match {
            case Some(bytes) =>
              path("strict") {
                complete(HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, bytes)))
              } ~ actual(call)
            case None =>
              path("check-address") {
                extractRequest { req =>
                  if (req.attribute(AttributeKeys.remoteAddress).flatMap(_.toOption).exists(_.isLoopbackAddress))
                    complete(StatusCodes.OK)
                  else complete(StatusCodes.BadRequest)
                }
              } ~ actual(call)
          }
        }
      }
      val options = budget.fold(PekkoHttpServerConfig())(n => PekkoHttpServerConfig(maxOutstandingRequestsPerConnection = n))
      val binding = await(hosted.bind("127.0.0.1", 0, options))
      try check(binding, () => system.terminate())
      finally Try(await(binding.terminate(1.second)))
    } finally {
      routes.close()
      await(system.terminate())
    }
  }
}
