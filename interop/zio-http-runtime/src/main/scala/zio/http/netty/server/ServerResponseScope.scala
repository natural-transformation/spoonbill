package zio.http.netty.server

import java.util.concurrent.atomic.AtomicReference

import zio.{Exit, FiberRef, UIO, Unsafe, ZIO}

/** The Netty driver owns this lifetime from handler entry through the write.
  * A nested handler scope may close sooner, an application scope much later.
  */
final class ServerResponseScope private[server] () {
  import ServerResponseScope.State

  private val state = new AtomicReference[State](State.Running(Nil))

  /** Registration races the end of the write. A child fiber can outlive
    * its request. Once the request ends it can neither retain nor withdraw
    * a new response made by that fiber.
    */
  def onEnd(release: UIO[Unit]): UIO[Unit] =
    ZIO.succeed(state.updateAndGet(_.add(release))).unit

  /** Transfer an already owed release to the end of this write. Unlike a
    * newly offered body, a failing reader must never lose its release to a
    * concurrent end or to a handler fiber that outlived its request.
    */
  def onEndOrNow(release: UIO[Unit]): UIO[Unit] = ZIO.suspendSucceed {
    state.getAndUpdate(_.add(release)) match {
      case State.Running(_) => ZIO.unit
      case State.Over       => release
    }
  }.uninterruptible

  /** Detach all releases before running any of them. Run newest first,
    * even if one dies, then propagate defects to the driver.
    */
  private[server] def end: UIO[Unit] = ZIO.suspendSucceed {
    state.getAndSet(State.Over) match {
      case State.Running(releases) =>
        ZIO.foreach(releases)(_.exit).flatMap(exits => Exit.collectAll(exits).getOrElse(Exit.unit)).unit
      case State.Over => ZIO.unit
    }
  }.uninterruptible
}

object ServerResponseScope {
  private enum State {
    case Running(releases: List[UIO[Unit]])
    case Over

    def add(release: UIO[Unit]): State = this match {
      case Running(releases) => Running(release :: releases)
      case Over              => Over
    }
  }

  // Forks inherit the handler's lifetime. A join must keep the joiner's
  // lifetime even when the joined fiber came from a different request.
  private[server] val current: FiberRef[Option[ServerResponseScope]] =
    Unsafe.unsafe { implicit unsafe =>
      FiberRef.unsafe.make[Option[ServerResponseScope]](None, join = (joining, _) => joining)
    }

  /** Only the driver installs this value, around the handler and its
    * middleware. Replacing the handler's environment preserves it.
    */
  val get: UIO[Option[ServerResponseScope]] = current.get
}
