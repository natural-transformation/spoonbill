package spoonbill.pekko

import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse}
import org.apache.pekko.http.scaladsl.server.Directives.complete
import javax.net.ssl.SSLEngine
import spoonbill.reactivestreams.ActorTlsContract

final class PekkoTlsSpec extends ActorTlsContract {
  protected def application(engine: () => SSLEngine, payload: Array[Byte]): Application =
    new SimplePekkoHttpSpoonbillApp(Some(PekkoHttpServerConfig(tlsEngine = Some(engine)))) with Application {
      def service: PekkoHttpService =
        _ => complete(HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, payload)))
      def start() = bind("127.0.0.1", 0)
      def stop() = actorSystem.terminate()
    }
}
