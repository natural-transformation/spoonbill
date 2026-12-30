package spoonbill.effect.scoped

import scala.collection.mutable
import spoonbill.effect.Effect
import ScopeMachine.{Cause, Outcome}
import StreamControl.*

/** A host owns one receipt for one direction. Registration, stop and
  * completion commit under the transfer's own boundary. Only immutable
  * decisions and callback registration happen there. In particular a
  * waiter can leave without canceling the transfer or taking a failure.
  */
private[spoonbill] abstract class TransferReceipt[F[_]] private[scoped] (
  gate: Boundary, report: Throwable => Unit, f: Effect[F]
) {
  import ReceiptMachine.{Event, State}

  private var state: State[Action] = State.Ready
  private val waiters = mutable.Map.empty[Object, Effect.Promise[Outcome]]

  /** Execute once. The result remains available even if this caller leaves. */
  def transfer[A](source: Stream[F, A], sink: Resource[F, Sink[F, A]]): F[Outcome]

  private def move(event: Event[Action])(using batch: Batch): Boolean = {
    val decision = ReceiptMachine.step(state, event)
    state = decision.state
    decision.stop.foreach(_(batch))
    decision.notifyWaiters.foreach { result =>
      waiters.valuesIterator.foreach(cb => batch += (() => cb(Right(result))))
      waiters.clear()
    }
    decision.report.foreach(c => batch += (() => guardReport(report, StreamControl.error(c))))
    decision.acknowledged
  }

  // The interpreter invokes these only inside the parent's admission or
  // completion commit. No host can publish an outcome on a child's behalf.
  private[scoped] final def ready: Boolean = state == State.Ready
  private[scoped] final def start(stop: Action)(using Batch): Unit = { move(Event.Start(stop)); () }
  private[scoped] final def refuse()(using Batch): Unit = { move(Event.Stop); () }
  private[scoped] final def store(result: Outcome)(using Batch): Unit = { move(Event.Complete(result)); () }

  /** Withdraw this exchange's interest. Stop is a separate host decision. */
  final def end(): Unit = gate.commit { move(Event.End); () }
  final def requestStop(): Unit = gate.commit { move(Event.Stop); () }

  /** Inspect a cause from this receipt before deciding how to handle it.
    * Reading the original exception leaves its disposition unchanged.
    */
  final def error(cause: Cause): Throwable = {
    val belongs = gate.synchronized {
      state match {
        case State.Stored(_, causes) => causes.contains(cause)
        case _                       => false
      }
    }
    require(belongs, "Cause does not belong to this receipt")
    StreamControl.error(cause)
  }

  /** Only the first acknowledgement of an outstanding cause succeeds. */
  final def handled(cause: Cause): Boolean = gate.commit(move(Event.Handle(cause)))

  final def outcome: F[Outcome] = f.delayAsync {
    val key = new Object
    f.guarantee(f.promise[Outcome] { cb =>
      gate.commit {
        state match {
          case State.Stored(result, _) => summon[Batch] += (() => cb(Right(result)))
          case _ => waiters(key) = cb
        }
      }
    })(f.delay { gate.synchronized { waiters -= key; () } })
  }
}
