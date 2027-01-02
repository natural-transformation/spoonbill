package spoonbill.akka

import _root_.akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse}
import _root_.akka.http.scaladsl.server.Directives.complete
import javax.net.ssl.SSLEngine
import spoonbill.reactivestreams.ActorTlsContract

final class AkkaTlsSpec extends ActorTlsContract {
  protected def application(engine: () => SSLEngine, payload: Array[Byte]): Application =
    new SimpleAkkaHttpSpoonbillApp(Some(AkkaHttpServerConfig(tlsEngine = Some(engine)))) with Application {
      def service: AkkaHttpService =
        _ => complete(HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, payload)))
      def start() = bind("127.0.0.1", 0)
      def stop() = actorSystem.terminate()
    }
}
