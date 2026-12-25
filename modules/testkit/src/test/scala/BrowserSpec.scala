import spoonbill.Context
import spoonbill.Context.ElementId
import spoonbill.Context.EventDataDecoder
import spoonbill.testkit.{Action, Browser}
import org.scalatest.flatspec.AsyncFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.Future

class BrowserSpec extends AsyncFlatSpec with Matchers {

  "Browser().access" should "emulate transitions" in {
    Browser()
      .access[Future, String, Any]("hello", _.transition(_ + " world"))
      .map { actions =>
        actions shouldEqual List(Action.Transition("hello world"))
      }
  }

  it should "record a partial transition only where it is defined" in {
    Browser()
      .access[Future, String, Boolean](
        "hello",
        access =>
          for {
            _     <- access.maybeTransition { case "bye" => "never" }
            miss  <- access.maybeTransitionForce { case "bye" => "never" }
            _     <- access.publish(miss)
            hit   <- access.maybeTransitionForce { case "hello" => "hello world" }
            _     <- access.publish(hit)
          } yield ()
      )
      .map { actions =>
        actions shouldEqual List(Action.Publish(false), Action.Transition("hello world"), Action.Publish(true))
      }
  }

  it should "record a matched identity even when a scoped write was just rejected" in {
    Browser()
      .access[Future, Int, Boolean](
        8,
        access => {
          val digit = access.imap[Int]({ case n => n }, { case (_, n) if n < 10 => n })
          for {
            rejected <- digit.maybeTransitionForce { case 8 => 10 }
            _        <- access.publish(rejected)
            identity <- digit.maybeTransitionForce { case n => n }
            _        <- access.publish(identity)
          } yield ()
        }
      )
      .map { actions =>
        actions shouldEqual List(Action.Publish(false), Action.Transition(8), Action.Publish(true))
      }
  }

  it should "emulate property set" in {
    val e1 = new ElementId(Some("e1"))
    Browser()
      .property(e1, "value", "hello")
      .access[Future, String, Any](
        "",
        access =>
          access.valueOf(e1).flatMap { v =>
            access.property(e1).set("value", s"$v world")
          }
      )
      .map { actions =>
        actions shouldEqual List(Action.PropertySet(e1, "value", "hello world"))
      }
  }

  it should "decode typed values and event data" in {
    final case class CustomEvent(value: String)
    implicit val customEventDecoder: EventDataDecoder[CustomEvent] =
      EventDataDecoder.instance(value => Right(CustomEvent(value)))

    val duration = new ElementId(Some("duration"))
    val enabled = new ElementId(Some("enabled"))

    Browser()
      .value(duration, "42")
      .property(enabled, "checked", "true")
      .access[Future, String, Any](
        "",
        access =>
          for {
            decodedDuration <- access.valueAs[Int](duration)
            decodedEnabled  <- access.checked(enabled)
            decodedEvent    <- access.eventDataAs[CustomEvent]
            _               <- access.publish(s"$decodedDuration/$decodedEnabled/${decodedEvent.value}")
          } yield (),
        eventData = "typed-event"
      )
      .map { actions =>
        actions shouldEqual List(Action.Publish("42/true/typed-event"))
      }
  }

  it should "emulate focus" in {
    val e1 = new ElementId(Some("e1"))
    Browser()
      .access[Future, String, Any]("", _.focus(e1))
      .map { actions =>
        actions shouldEqual List(Action.Focus(e1))
      }
  }

  it should "emulate afterRender effects" in {
    val e1 = new ElementId(Some("e1"))
    Browser()
      .access[Future, String, Any](
        "hello",
        access =>
          for {
            _ <- access.transition(_ + " world")
            _ <- access.afterRender(_.focus(e1))
          } yield ()
      )
      .map { actions =>
        actions shouldEqual List(
          Action.Transition("hello world"),
          Action.Focus(e1)
        )
      }
  }

  it should "emulate reset form" in {
    val e1 = new ElementId(Some("e1"))
    Browser()
      .access[Future, String, Any]("", _.resetForm(e1))
      .map { actions =>
        actions shouldEqual List(Action.ResetForm(e1))
      }
  }

  it should "emulate message publishing" in {
    Browser()
      .access[Future, String, Any]("", _.publish("hello world"))
      .map { actions =>
        actions shouldEqual List(Action.Publish("hello world"))
      }
  }

  it should "emulate evalJs" in {
    Browser()
      .mockJs("function foo() { return 1 }")
      .mockJs("function bar() { return Promise.resolve(2) }")
      .access[Future, String, Any](
        "",
        access =>
          for {
            foo <- access.evalJs("foo()")
            bar <- access.evalJs("bar()")
            _   <- access.publish(s"$foo $bar")
          } yield ()
      )
      .map { actions =>
        actions shouldEqual List(
          Action.EvalJs(Right("1")),
          Action.EvalJs(Right("2")),
          Action.Publish("1 2")
        )
      }
  }

  "Browser.event" should "emulate event propagation" in {

    val context = Context[Future, String, Any]

    import context._
    import avocet.dsl._
    import avocet.dsl.html._

    def onClick(access: Access) =
      access.publish("hello world")

    val dom = body(
      div("Hello world"),
      button(
        event("click")(onClick),
        name := "my-button",
        "Click me"
      )
    )

    Browser()
      .event(
        state = "",
        dom = dom,
        event = "click",
        target = _.byName("my-button").headOption.map(_.id)
      )
      .map { actions =>
        actions shouldEqual List(Action.Publish("hello world"))
      }
  }

  it should "submit a form when clicking a submit button" in {
    val context = Context[Future, String, Any]

    import context._
    import avocet.dsl._
    import avocet.dsl.html._

    def onSubmit(access: Access) =
      access.publish("submitted")

    val dom = form(
      event("submit")(onSubmit),
      button(
        `type` := "submit",
        name := "submit-button",
        "Submit"
      )
    )

    Browser()
      .event(
        state = "",
        dom = dom,
        event = "click",
        target = _.byName("submit-button").headOption.map(_.id)
      )
      .map { actions =>
        actions shouldEqual List(Action.Publish("submitted"))
      }
  }

  it should "emulate event propagation when targeting by ElementId" in {

    val context = Context[Future, String, Any]

    import context._
    import avocet.dsl._
    import avocet.dsl.html._

    val clickTarget = elementId(Some("click-target"))

    def onClick(access: Access) =
      access.publish("clicked")

    val dom = body(
      button(
        clickTarget,
        event("click")(onClick),
        "Click me"
      )
    )

    Browser()
      .eventByElementId(
        state = "",
        dom = dom,
        event = "click",
        targetElementId = clickTarget
      )
      .map(actions => actions shouldEqual List(Action.Publish("clicked")))
  }
}
