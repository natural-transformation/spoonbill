package bench

import avocet.dsl.*
import avocet.dsl.html.*
import scala.concurrent.Future
import spoonbill.{Component, Context}
import spoonbill.state.javaSerialization.*

/** Counter state. `count` changes on every click; every row depends on it. */
final case class Counter(count: Int)

/**
 * A small "user app": one button and `rows` text rows that all change on each
 * click, so every event produces a real render, diff and DOM patch.
 * Element ids: html=1, injected head=1_1, body=1_2, button=1_2_1.
 */
object CounterPage {
  val rows: Int = sys.props.get("bench.rows").map(_.toInt).getOrElse(50)

  val context = Context[Future, Counter, Any]
  import context.*

  private object SelectableRow extends Component[Future, Boolean, String, Unit](false, "selectable-row") {
    def render(label: String, selected: Boolean): this.context.Node =
      button(if (selected) s"Selected: $label" else label, this.context.event("click")(_.transition(!_)))
  }

  enum Layout { case Plain, Localized, Components }

  private def table(layout: Layout, count: Int): context.Node = layout match {
    case Layout.Plain      => div((1 to rows).map(row => div(s"row $row value ${count * row}")))
    case Layout.Localized  => div((1 to rows).map(row => div(s"商品番号 $row の在庫数は ${count * row} 個です")))
    case Layout.Components => div((1 to rows).map(row => SelectableRow(s"row $row value ${count * row}")))
  }

  def document(state: Counter): context.Node = render(Layout.Plain)(state)

  def render(layout: Layout)(state: Counter): context.Node =
    optimize {
      Html(
        body(
          button(
            "increment",
            event("click")(access => access.transition(current => current.copy(count = current.count + 1)))
          ),
          div(s"count=${state.count}"),
          table(layout, state.count)
        )
      )
    }
}
