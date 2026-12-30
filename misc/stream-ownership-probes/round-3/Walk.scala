package spoonbill.effect.proposal

import ScopeMachine.*, Event.*, Command.*
import scala.collection.mutable

/** Every order of events for a few members and a few tickets of one scope: openings that succeed, fail or fail after their handoff, operations, linked children with
  * every kind of outcome, stop, signals, failures and stale repeats. The walk keeps its own record of what really happened, and follows every failure to see who is told.
  */
object Walk {
  enum Handle { case Opening, Live, Closing, Gone }
  final case class World(model: State, handles: Map[Id, Handle], ended: Set[Id], signaled: Set[Id], acked: Set[Id], running: Set[Work], linked: Set[Work], canceled: Set[Work],
    stopped: Option[Exit], told: Map[Cause, Int], notified: Boolean, order: Vector[Id], tickets: Vector[Work])

  def main(args: Array[String]): Unit = {
    val inputs = args(0).toInt; val works = args(1).toInt; val limit = args(2).toInt
    def fresh = Vector.fill(4)(new Cause); val open = fresh; val back = fresh; val sign = fresh; val close = fresh; val fail = fresh; val clean = fresh; val host = new Cause
    val kinds = List("opening" -> open, "rollback" -> back, "interrupt" -> sign, "close" -> close, "work" -> fail, "cleanup of a child" -> clean); def kind(c: Cause) = kinds.collectFirst { case (n, cs) if cs.contains(c) => n }.getOrElse("host")
    val seen = mutable.HashSet.empty[World]; val todo = mutable.ArrayDeque.empty[World]; var steps = 0L; var ends = 0
    val twice = mutable.Map.empty[String, Int].withDefaultValue(0); val lost = mutable.Map.empty[String, Int].withDefaultValue(0); var stuck = 0
    def failure(e: Exit) = e match { case Exit.Failed(c) => List(c); case _ => Nil }

    def events(w: World): List[Event] = {
      val perMember = w.order.toList.zipWithIndex.flatMap { case (id, n) => (w.handles(id) match {
        case Handle.Opening => List(Acquired(id), Aborted(id, Exit.Canceled), Aborted(id, Exit.Failed(open(n)), Some(back(n))), RejectedHandle(id, Exit.Canceled), RejectedHandle(id, Exit.Failed(open(n))), End(id), Released(id, None))
        case Handle.Live    => List(End(id), Acquired(id), RejectedHandle(id, Exit.Canceled), Released(id, None)) ++ Model.moved(id)
        case Handle.Closing => List(Released(id, None), Released(id, Some(close(n))), End(id), Acquired(id))
        case Handle.Gone    => List(Released(id, None), End(id), Acquired(id), Aborted(id, Exit.Canceled)) }) ++ (if (w.signaled(id) && !w.acked(id)) List(Interrupted(id), Interrupted(id, Some(sign(n)))) else List(Interrupted(id))) }
      val perTicket = w.tickets.toList.zipWithIndex.flatMap { case (t, n) =>
        if (!w.running(t)) List(Exited(t, Outcome(Exit.Completed)), Attached(t))
        else Attached(t) :: List(Exit.Completed, Exit.Canceled, Exit.Failed(fail(n))).map(e => Exited(t, Outcome(e))) ++
          (if (t.role == Role.Child) List(Exit.Completed, Exit.Canceled, Exit.Failed(fail(n))).map(e => Exited(t, Outcome(e, Some(clean(n))))) else w.stopped.toList.collect { case f: Exit.Failed => Exited(t, Outcome(f)) }) }
      val live = w.order.filter(id => w.handles(id) == Handle.Live).toSet; val uses = (Set.empty[Id] :: live.subsets().toList).distinct
      perMember ++ perTicket ++ (if (w.tickets.size < works) uses.flatMap(ids => List(Enter(ids), LinkChild(ids))) else Nil) ++ (if (w.order.size < inputs) List(Reserve) else Nil) ++ List(Finish(Exit.Completed), Finish(Exit.Canceled), Finish(Exit.Failed(host))) }

    def advance(w: World, e: Event): World = {
      val (model, commands) = step(w.model, e); def bad(m: String): Nothing = throw new AssertionError(s"$m\n  before $w\n  event $e\n  commands $commands")
      val wasOpen = w.stopped.isEmpty; val stop = commands.collectFirst { case Stopped(x) => x }; if (stop.nonEmpty && !wasOpen) bad("stopped twice")
      var n = w.copy(model = model, stopped = w.stopped.orElse(stop)); var causes = List.empty[Cause]; var answered = List.empty[Cause] // told to the one who waits for the child
      e match { // what really happened
        case Reserve => commands.toList match { case List(Acquire(id)) if wasOpen => if (n.handles.contains(id)) bad("an ID twice"); n = n.copy(handles = n.handles + (id -> Handle.Opening), order = n.order :+ id); case List(Refuse) if !wasOpen => ; case _ => bad("reserve") }
        case Acquired(id) if w.handles(id) == Handle.Opening => n = n.copy(handles = n.handles + (id -> Handle.Live)); if (commands.contains(Admit(id)) != wasOpen) bad("admit exactly while open")
        case RejectedHandle(id, why) if w.handles(id) == Handle.Opening => causes = failure(why); n = n.copy(handles = n.handles + (id -> Handle.Live), ended = n.ended + id); if (commands.exists(_.isInstanceOf[Admit])) bad("a rejected handle is published"); if (wasOpen && stop.isEmpty) bad("a failed opening does not stop")
        case Aborted(id, why, r) if w.handles(id) == Handle.Opening => causes = failure(why) ++ r; n = n.copy(handles = n.handles + (id -> Handle.Gone))
        case End(id) if w.handles(id) == Handle.Live && wasOpen => n = n.copy(ended = n.ended + id)
        case Interrupted(id, r) if w.signaled(id) && !w.acked(id) => causes = r.toList; n = n.copy(acked = n.acked + id)
        case Released(id, r) if w.handles(id) == Handle.Closing => causes = r.toList; n = n.copy(handles = n.handles + (id -> Handle.Gone))
        case Enter(_) | LinkChild(_) => val (uses, role) = e match { case Enter(u) => (u, Role.Operation); case LinkChild(u) => (u, Role.Child); case _ => bad("?") }
          val may = wasOpen && uses.forall(id => w.handles.get(id).contains(Handle.Live) && !w.ended(id))
          commands.toList match { case List(Run(t)) if may && t.role == role && t.uses == uses => if (n.tickets.contains(t)) bad("a ticket twice"); n = n.copy(running = n.running + t, tickets = n.tickets :+ t, linked = if (role == Role.Child) n.linked + t else n.linked); case List(Refuse) if !may => ; case _ => bad("enter") }
        case Attached(t) if w.running(t) => n = n.copy(linked = n.linked + t)
        case Exited(t, o) if w.running(t) => causes = (failure(o.exit) ++ o.cleanupError).distinct; n = n.copy(running = n.running - t)
          if (t.role == Role.Child) { if (!commands.contains(ChildResult(t, o))) bad("a child's result is not delivered"); if (stop.nonEmpty) bad("a child ended its parent"); answered = if (o.exit == Exit.Completed) causes else failure(o.exit) }
          else if (wasOpen && !o.succeeded && stop.isEmpty) bad("a failed operation does not stop")
        case Finish(x) if wasOpen => causes = failure(x)
        case m if w.order.exists(id => Model.moved(id).contains(m)) => val id = w.order.find(id => Model.moved(id).contains(m)).get // a claim
          val may = wasOpen && w.handles(id) == Handle.Live && !w.ended(id) && !w.running.exists(_.uses(id)); if (may == (commands == Set(Refuse)) || commands.size != 1) bad("a claim")
          if (may) n = n.copy(handles = n.handles + (id -> Handle.Gone), ended = n.ended + id)
        case _ => if (commands.nonEmpty && commands != Set(Refuse)) bad("a stale event did something") }
      commands.foreach {
        case StopOpening(id) => if (stop.isEmpty || n.handles(id) != Handle.Opening) bad("stop signal"); n = n.copy(signaled = n.signaled + id)
        case Interrupt(id) => if (stop.isEmpty || n.handles(id) != Handle.Live || w.signaled(id)) bad("interrupt"); n = n.copy(signaled = n.signaled + id)
        case Release(id) => if (w.handles(id) == Handle.Closing || n.handles(id) != Handle.Live) bad("release needs an open handle"); if (n.running.exists(_.uses(id))) bad("released under a running ticket"); if (n.signaled(id) && !n.acked(id)) bad("released before its signal has settled"); if (!n.ended(id) && n.stopped.isEmpty) bad("released without a reason"); n = n.copy(handles = n.handles + (id -> Handle.Closing))
        case Cancel(t) => if (w.canceled(t) || !n.running(t) || !n.linked(t)) bad("cancel"); n = n.copy(canceled = n.canceled + t)
        case Retired(id) => if (n.stopped.nonEmpty || n.handles(id) != Handle.Gone) bad("retired")
        case Notify(o) => if (w.notified) bad("notified twice"); if (o.exit != n.stopped.get) bad("the first exit has to win"); n = n.copy(notified = true)
        case _ => () }
      val over = n.stopped.nonEmpty && n.handles.values.forall(_ == Handle.Gone) && n.running.isEmpty && n.signaled.forall(n.acked)
      if (over != n.notified) bad("the outcome is missing or early"); if (n.stopped.nonEmpty) n.linked.foreach(t => if (n.running(t) && !n.canceled(t)) bad("a linked ticket was not cancelled"))
      if (n.stopped.nonEmpty && !n.notified && n.running.isEmpty && !n.signaled.exists(!n.acked(_)) && !n.handles.values.exists(h => h == Handle.Opening || h == Handle.Closing)) stuck += 1
      // who is told of each failure: the exit, the first cleanup error, a report, or the one who waits for the child
      causes.foreach(c => n = n.copy(told = n.told.updated(c, n.told.getOrElse(c, 0)))); def tell(c: Cause): Unit = n = n.copy(told = n.told.updated(c, n.told.getOrElse(c, 0) + 1))
      if (args.contains("nobody") && !wasOpen) () else answered.foreach(tell) // "nobody": once the scope has stopped, the caller of a child is gone
      commands.foreach { case Report(c) => tell(c); case Stopped(Exit.Failed(c)) => tell(c); case Notify(o) => o.cleanupError.foreach(c => if (o.exit != Exit.Failed(c)) tell(c)); case _ => () }
      if (n.notified && !w.notified) n.told.foreach { (c, times) => if (times == 0) lost(kind(c)) += 1; if (times > 1) twice(kind(c)) += 1 }
      n }

    val first = World(initial(new Owner), Map.empty, Set.empty, Set.empty, Set.empty, Set.empty, Set.empty, Set.empty, None, Map.empty, false, Vector.empty, Vector.empty); seen += first; todo += first
    while (todo.nonEmpty && seen.size < limit) { val w = todo.removeHead(); if (w.notified) ends += 1; events(w).foreach { e => steps += 1; val n = advance(w, e); if (seen.add(n)) todo += n } }
    def list(m: mutable.Map[String, Int]) = if (m.isEmpty) "none" else m.toList.sortBy(-_._2).map((k, v) => s"$k $v").mkString(", ")
    println(s"${Model.name} | $inputs members, $works tickets${if (args.contains("nobody")) ", after a stop nobody waits for a child" else ""}: ${seen.size} situations${if (todo.nonEmpty) " (stopped at the limit)" else ", all of them"}, $steps steps, $ends ends. Without an answer that somebody owes: $stuck. Told to nobody: ${list(lost)}. Told twice: ${list(twice)}") }
}
