import spoonbill._
import spoonbill.pekko._
import spoonbill.server._
import spoonbill.state.javaSerialization._

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

object PekkoHttpExample extends SimplePekkoHttpSpoonbillApp {

  val applicationContext = Context[Future, Boolean, Any]

  import applicationContext._
  import avocet.dsl._
  import html.{body, button, Html}

  private val config = SpoonbillServiceConfig[Future, Boolean, Any](
    stateLoader = StateLoader.default(false),
    document = s => optimize {
      Html(
        body(
          s"Hello akka-http: $s",
          button("Click me!",
            event("click")(_.transition(!_))
          )
        )
      )
    }
  )

  def service: ManagedHttpRoutes[PekkoHttpService] = pekkoHttpService(config)
}
