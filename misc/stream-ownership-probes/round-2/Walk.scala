package spoonbill.effect.proposal

import ScopeMachine.*, Event.*, Command.*
import scala.collection.mutable

/** Every order of events for a few inputs, a few pieces of work, one stop, signals, failures and stale repeats.
  * The walk keeps its own record of what really happened, and follows every failure to see where it is mentioned.
  */
object Walk {
  enum Handle { case Opening, Live, Closing, Gone }
  enum Use { case Running, Over }
  final case class World(model: State, handles: Map[Id, Handle], ended: Set[Id], signaled: Set[Id], acked: Set[Id], work: Map[Work, Use], linked: Set[Work], cancelled: Set[Work],
    stopped: Option[Exit], told: Map[Cause, Int], notified: Boolean, order: Vector[Id], tickets: Vector[Work], needs: Map[Id, Set[Id]])

  def main(args: Array[String]): Unit = {
    val inputs = args(0).toInt; val works = args(1).toInt
    val open = Vector.fill(8)(new Cause); val back = Vector.fill(8)(new Cause); val sign = Vector.fill(8)(new Cause); val close = Vector.fill(8)(new Cause); val fail = Vector.fill(8)(new Cause); val host = new Cause
    val seen = mutable.HashSet.empty[World]; val todo = mutable.ArrayDeque.empty[World]; var steps = 0L; var ends = 0; val twice = mutable.Map.empty[String, Int].withDefaultValue(0); val lost = mutable.Map.empty[String, Int].withDefaultValue(0); var stuck = 0
    def causes(e: Event): List[Cause] = (e match { case Aborted(_, w, r) => (w match { case Exit.Failed(c) => List(c); case _ => Nil }) ++ r; case Interrupted(_, r) => r.toList; case Released(_, r) => r.toList
      case Exited(_, o) => (o.exit match { case Exit.Failed(c) => List(c); case _ => Nil }) ++ o.cleanupError; case Finish(Exit.Failed(c)) => List(c); case _ => Nil }).distinct

    def events(w: World): List[Event] = {
      val k = w.order.zipWithIndex.toMap
      val perHandle = w.order.toList.flatMap { id => val n = k(id); (w.handles(id) match {
        case Handle.Opening => List(Acquired(id), Aborted(id, Exit.Canceled), Aborted(id, Exit.Failed(open(n))), Aborted(id, Exit.Failed(open(n)), Some(back(n))), End(id), Released(id, None))
        case Handle.Live    => List(End(id), Acquired(id), Released(id, None))
        case Handle.Closing => List(Released(id, None), Released(id, Some(close(n))), End(id), Acquired(id))
        case Handle.Gone    => List(Released(id, None), End(id), Acquired(id)) }) ++
        (if (w.signaled(id) && !w.acked(id)) List(Interrupted(id), Interrupted(id, Some(sign(n)))) else List(Interrupted(id))) }
      val perWork = w.tickets.toList.zipWithIndex.flatMap { case (t, n) => if (w.work(t) == Use.Over) List(Exited(t, Outcome(Exit.Completed)), Attached(t)) else List(Attached(t), Exited(t, Outcome(Exit.Completed)), Exited(t, Outcome(Exit.Canceled)), Exited(t, Outcome(Exit.Failed(fail(n)))), Exited(t, Outcome(w.stopped.collect { case f: Exit.Failed => f }.getOrElse(Exit.Completed)))) }
      val live = w.order.filter(id => w.handles(id) == Handle.Live).toSet
      val enter = if (w.tickets.size < works) (Set.empty[Id] :: live.subsets().toList).distinct.map(Enter(_)) ++ w.order.headOption.map(id => Enter(Set(id))) else Nil
      perHandle ++ perWork ++ enter ++ (if (w.order.size < inputs) Model.reserve(Set.empty) :: (if (Model.patched) live.toList.filterNot(w.ended).map(id => Model.reserve(Set(id))) else Nil) else Nil) ++
        (if (Model.patched) w.tickets.toList.filter(w.work(_) == Use.Running).flatMap(t => List(Model.childClosed(t, Outcome(Exit.Completed)), Model.childClosed(t, Outcome(Exit.Canceled)))) else Nil) ++ List(Finish(Exit.Completed), Finish(Exit.Canceled), Finish(Exit.Failed(host)))
    }
    def advance(w: World, e: Event): World = {
      val (model, commands) = step(w.model, e); def bad(m: String): Nothing = throw new AssertionError(s"$m\n  before $w\n  event $e\n  commands $commands")
      val wasOpen = w.stopped.isEmpty; var n = w.copy(model = model); val stop = commands.collectFirst { case Stopped(x) => x }
      if (stop.nonEmpty && !wasOpen) bad("stopped twice"); if (stop.nonEmpty) n = n.copy(stopped = stop)
      e match { // what really happened
        case r if Model.needs(r).nonEmpty => commands.toList match { case List(Acquire(id)) if wasOpen => if (n.handles.contains(id)) bad("an ID twice"); n = n.copy(handles = n.handles + (id -> Handle.Opening), order = n.order :+ id, needs = n.needs + (id -> Model.needs(r).get)); case List(Refuse) if !wasOpen => ; case _ => bad("reserve") }
        case Acquired(id) if w.handles(id) == Handle.Opening => n = n.copy(handles = n.handles + (id -> Handle.Live)); if (commands.contains(Admit(id)) != wasOpen) bad("admit exactly while open")
        case Aborted(id, _, _) if w.handles(id) == Handle.Opening => n = n.copy(handles = n.handles + (id -> Handle.Gone))
        case End(id) if w.handles(id) == Handle.Live && wasOpen => n = n.copy(ended = n.ended + id)
        case Interrupted(id, _) if w.signaled(id) => n = n.copy(acked = n.acked + id)
        case Released(id, _) if w.handles(id) == Handle.Closing => n = n.copy(handles = n.handles + (id -> Handle.Gone))
        case Enter(uses) => val may = wasOpen && uses.forall(id => w.handles.get(id).contains(Handle.Live) && !w.ended(id)); commands.toList match { case List(Run(t)) if may => if (n.work.contains(t)) bad("a ticket twice"); n = n.copy(work = n.work + (t -> Use.Running), tickets = n.tickets :+ t); case List(Refuse) if !may => ; case _ => bad("enter") }
        case Attached(t) if w.work(t) == Use.Running => n = n.copy(linked = n.linked + t)
        case Exited(t, _) if w.work(t) == Use.Running => n = n.copy(work = n.work + (t -> Use.Over))
        case c if Model.patched => w.tickets.find(t => w.work(t) == Use.Running && (c == Model.childClosed(t, Outcome(Exit.Completed)) || c == Model.childClosed(t, Outcome(Exit.Canceled)))).foreach { t => n = n.copy(work = n.work + (t -> Use.Over)); if (wasOpen && stop.nonEmpty) bad("a child ended its parent") }
        case _ => () }
      commands.foreach {
        case StopOpening(id) => if (stop.isEmpty || n.handles(id) != Handle.Opening) bad("stop signal"); n = n.copy(signaled = n.signaled + id)
        case Interrupt(id) => if (stop.isEmpty || n.handles(id) != Handle.Live || w.signaled(id)) bad("interrupt"); n = n.copy(signaled = n.signaled + id)
        case Release(id) => if (w.handles(id) == Handle.Closing || n.handles(id) != Handle.Live) bad("release needs an open handle"); if (n.work.exists((t, u) => u == Use.Running && t.uses(id))) bad("released under running work"); if (n.needs.exists((k, ids) => ids(id) && n.handles(k) != Handle.Gone)) bad("released before a member that needs it"); if (n.signaled(id) && !n.acked(id)) bad("released before its signal has settled"); if (!n.ended(id) && n.stopped.isEmpty) bad("released without a reason"); n = n.copy(handles = n.handles + (id -> Handle.Closing))
        case Cancel(t) => if (w.cancelled(t) || n.work(t) == Use.Over || !n.linked(t)) bad("cancel"); n = n.copy(cancelled = n.cancelled + t)
        case Retired(id) => if (n.stopped.nonEmpty || n.handles(id) != Handle.Gone) bad("retired")
        case Notify(o) => if (w.notified) bad("notified twice"); if (o.exit != n.stopped.get) bad("the first exit has to win"); n = n.copy(notified = true)
        case _ => () }
      val over = n.stopped.nonEmpty && n.handles.values.forall(_ == Handle.Gone) && n.work.values.forall(_ == Use.Over) && n.signaled.forall(n.acked)
      if (over != n.notified) bad("the outcome is missing or early"); if (n.stopped.nonEmpty) n.linked.foreach(t => if (n.work(t) == Use.Running && !n.cancelled(t)) bad("a linked effect was not cancelled"))
      // obligations: is there always an answer that somebody still owes?
      if (n.stopped.nonEmpty && !n.notified && !n.handles.exists((id, h) => h == Handle.Opening || h == Handle.Closing || (h == Handle.Live && ((n.signaled(id) && !n.acked(id)) || n.work.exists((t, u) => u == Use.Running && t.uses(id)) || n.needs.exists((k, ids) => ids(id) && n.handles(k) != Handle.Gone)))) && !n.work.values.exists(_ == Use.Running) && !n.signaled.exists(!n.acked(_))) stuck += 1
      // where is every failure mentioned: as the exit, as the first cleanup error, or in a report
      val real = e match { case Aborted(id, _, _) => w.handles(id) == Handle.Opening; case Released(id, _) => w.handles(id) == Handle.Closing; case Interrupted(id, _) => w.signaled(id) && !w.acked(id); case Exited(t, _) => w.work(t) == Use.Running; case Finish(_) => wasOpen; case _ => false }
      if (real) causes(e).foreach(c => n = n.copy(told = n.told.updated(c, n.told.getOrElse(c, 0))))
      commands.foreach { case Report(c) => n = n.copy(told = n.told.updated(c, n.told.getOrElse(c, 0) + 1)); case Stopped(Exit.Failed(c)) => n = n.copy(told = n.told.updated(c, n.told.getOrElse(c, 0) + 1)); case _ => () }
      commands.foreach { case Notify(o) => o.cleanupError.foreach(c => if (o.exit != Exit.Failed(c)) n = n.copy(told = n.told.updated(c, n.told.getOrElse(c, 0) + 1))); case _ => () }
      if (n.notified && !w.notified) n.told.foreach { (c, times) => if (times == 0) lost(kind(c)) += 1; if (times > 1) twice(kind(c)) += 1 }
      n
    }
    def kind(c: Cause): String = if (open.contains(c)) "opening" else if (back.contains(c)) "rollback" else if (sign.contains(c)) "interrupt" else if (close.contains(c)) "close" else if (fail.contains(c)) "work" else "host or read"
    val first = World(initial(new Owner), Map.empty, Set.empty, Set.empty, Set.empty, Map.empty, Set.empty, Set.empty, None, Map.empty, false, Vector.empty, Vector.empty, Map.empty); seen += first; todo += first
    val limit = args(2).toInt
    while (todo.nonEmpty && seen.size < limit) { val w = todo.removeHead(); if (w.notified) ends += 1; events(w).foreach { e => steps += 1; val n = advance(w, e); if (seen.add(n)) todo += n } }
    println(s"${if (Model.patched) "with 1-model.diff" else "as written"} | $inputs inputs, $works effects: ${seen.size} situations${if (todo.nonEmpty) " (stopped at the limit)" else ", all of them"}, $steps steps, $ends ends. Each handle released once, never under running work, never before its signal has settled, one outcome. Without an answer that somebody owes: $stuck")
    println(s"${if (Model.patched) "with 1-model.diff" else "as written"} |   failures that nobody hears of: ${if (lost.isEmpty) "none" else lost.mkString(", ")}. Failures that are mentioned twice or more, by kind and number of ends: ${if (twice.isEmpty) "none" else twice.mkString(", ")}")
  }
}
