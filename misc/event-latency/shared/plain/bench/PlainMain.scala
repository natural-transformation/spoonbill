package bench

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.Materializer
import scala.concurrent.{ExecutionContext, Future}
import spoonbill.server.*

/** Unguarded counter app on the Pekko adapter. Usage: PlainMain <port>. */
object PlainMain {
  def main(args: Array[String]): Unit = {
    val port = args.headOption.fold(8080)(_.toInt)
    given system: ActorSystem   = ActorSystem("bench-plain")
    given ExecutionContext      = system.dispatcher
    given Materializer          = Materializer(system)
    val config = SpoonbillServiceConfig[Future, Counter, Any](
      stateLoader = StateLoader.default(Counter(0)),
      document = CounterPage.document
    )
    bindCounter(port, config)(identity).foreach { _ =>
      println(s"bench-plain ready on $port rows=${CounterPage.rows}")
    }
  }
}
