package spoonbill.pekko

import avocet.dsl.*
import avocet.dsl.html.*
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.{HttpRequest, StatusCodes}
import org.apache.pekko.persistence.Persistence
import org.apache.pekko.stream.{Materializer, SystemMaterializer}
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.Context
import spoonbill.server.{ManagedHttpRoutes, SpoonbillServiceConfig, StateLoader}
import spoonbill.state.javaSerialization.*

/**
 * A consumer can combine native Scala 3 typed/classic, persistence and HTTP
 * with the official adapter, without exclusions or a copied HTTP bridge.
 */
final class NativeScala3PekkoSpec extends AnyFreeSpec with Matchers {
  "native Scala 3 Pekko modules coexist with the official service" in {
    val typed                                                = ActorSystem[Nothing](Behaviors.empty, "native-scala3-adapter")
    implicit val classic: org.apache.pekko.actor.ActorSystem = typed.classicSystem
    implicit val ec: ExecutionContext                        = typed.executionContext
    implicit val materializer: Materializer                  = SystemMaterializer(typed).materializer
    val ctx                                                  = Context[Future, String, Any]
    import ctx.*
    val document: ctx.Render = state => Html(body(div(state)))
    val config = SpoonbillServiceConfig[Future, String, Any](
      stateLoader = StateLoader.default("native Scala 3"),
      document = document
    )
    try {
      Persistence(classic) should not be null
      val handle: ManagedHttpRoutes[PekkoHttpService] = pekkoHttpService(config)
      TestHttpServer.withPort(handle, 10.seconds) { port =>
        def request() = Await.result(Http().singleRequest(HttpRequest(uri = s"http://127.0.0.1:$port/")), 10.seconds)
        val response = request()
        response.status shouldBe StatusCodes.OK
        val html = Await.result(response.entity.toStrict(5.seconds), 10.seconds).data.utf8String
        html should include("native Scala 3")
        html should include("render:'")
        handle.close()
        Await.result(handle.termination, 10.seconds)
        handle.isReady shouldBe false
        val stopped = request()
        stopped.discardEntityBytes()
        stopped.status shouldBe StatusCodes.ServiceUnavailable
      }
    } finally {
      typed.terminate()
      Await.result(typed.whenTerminated, 10.seconds)
    }
  }
}
