package bench

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.Materializer
import scala.concurrent.{ExecutionContext, Future}
import spoonbill.server.*

/** Unguarded counter app on the Pekko adapter. Usage: PlainMain <port> [plain|localized|components]. */
object PlainMain {
  def main(args: Array[String]): Unit = {
    val port = args.headOption.fold(8080)(_.toInt)
    val layout = args.lift(1).getOrElse("plain") match {
      case "plain"      => CounterPage.Layout.Plain
      case "localized"  => CounterPage.Layout.Localized
      case "components" => CounterPage.Layout.Components
      case other        => throw new IllegalArgumentException(s"Unknown counter page $other")
    }
    given system: ActorSystem   = ActorSystem("bench-plain")
    given ExecutionContext      = system.dispatcher
    given Materializer          = Materializer(system)
    val config = SpoonbillServiceConfig[Future, Counter, Any](
      stateLoader = StateLoader.default(Counter(0)),
      document = CounterPage.render(layout)
    )
    bindCounter(port, config)(identity).foreach { _ =>
      println(s"bench-plain ready on $port rows=${CounterPage.rows} layout=$layout")
    }
  }
}
