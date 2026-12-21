/*
 * Copyright 2017-2020 Aleksey Fomkin
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package spoonbill.server.internal.services

import java.util.UUID
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.annotation.tailrec
import spoonbill.Qsid
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.effect.syntax.*

import java.util.concurrent.CancellationException
import spoonbill.Metrics
import spoonbill.effect.{AsyncTable, Effect, Hub, Scheduler, StateCell, Stream}
import spoonbill.internal.{ApplicationInstance, DevMode, ExtensionRuntime, Frontend}
import spoonbill.server.SessionAccessDenied
import spoonbill.state.{StateDeserializer, StateManager, StateSerializer, StateStorage}
import spoonbill.state.ownership.{PageStore, StateRepository}
import spoonbill.state.ownership.StorageProtocol.{PageRef, Rejection}

/** Interprets admission, construction and retirement for one legacy attachment. */
private[services] final class LegacySessionLifecycle[F[_]: Effect, S: StateSerializer: StateDeserializer, M](
  service: SessionsService[F, S, M],
  qsid: Qsid,
  incomingStream: Stream[F, String],
  transport: PollAdmissionMachine.Transport,
  page: Option[UUID],
  activity: Option[Stream[F, Unit]]
) {
  import service.{App, Extensions, apps, config, extensionBound, pageService, reporter, scheduleIdle, scheduler}
  import reporter.Implicit

  private given scala.concurrent.ExecutionContext = service.viewExecutionContext

  private val (incomingConsumed, managedIncomingStream) = incomingStream.handleConsumed
  private val incomingHub: Hub[F, String]               = Hub(managedIncomingStream)

  private def attempt(operation: => F[Unit]): F[Unit] = Effect[F].delayAsync(operation).recover { case error =>
    reporter.error("Legacy session cleanup failed", error)
  }

  /**
   * What this attach created for the view.
   *
   * @param restore
   *   writes back the state the page was rendered with
   */
  private final case class View(
    frontend: Frontend[F],
    app: App,
    extensions: Option[Extensions],
    restore: () => F[Unit],
    remove: () => F[Unit]
  )

  // The view of this attach, once it exists. A failed attach rolls it back.
  private val created = new AtomicReference(Option.empty[View])
  // Set when the connection has closed. Setup then stops before the next
  // extension, and delivery does not start.
  private val lifecycle = new AtomicReference(LegacySessionMachine.State())
  @tailrec private def transition(event: LegacySessionMachine.Event): LegacySessionMachine.Command = {
    val before = lifecycle.get()
    val (next, command) = LegacySessionMachine.step(before, event)
    if (next eq before) command
    else if (lifecycle.compareAndSet(before, next)) command
    else transition(event)
  }

  /**
   * Closes the view, then destroys its extensions. It runs once, and to its
   * end: a cancelled request must not leave a view half retired.
   *
   * @param restore
   *   runs when the view is closed, before its stored state is released
   * @param registry
   *   settles the registration of this view. It runs last.
   */
  private def retire(view: View, cause: LegacySessionMachine.Cause)(restore: () => F[Unit], registry: () => F[Unit]): F[Unit] = {
    def execute(command: LegacySessionMachine.Command): F[Unit] = command match {
      case LegacySessionMachine.Command.Run(stage) =>
        import LegacySessionMachine.Stage
        val operation: F[Unit] = stage match {
          case Stage.StopExtensions => attempt(Effect[F].delay(view.extensions.foreach(_.stop())))
          case Stage.CancelInput => attempt(incomingStream.cancel())
          case Stage.CloseFrontend => attempt(view.frontend.close())
          case Stage.DestroyApplication => attempt(view.app.destroy())
          case Stage.DestroyExtensions => attempt(view.extensions.fold(Effect[F].unit)(_.destroy()))
          case Stage.Restore => attempt(restore())
          case Stage.RemoveStorage => attempt(view.remove())
          case Stage.SettleRegistry => attempt(registry())
        }
        operation.flatMap(_ => Effect[F].delay(transition(LegacySessionMachine.Event.Finished(stage)))).flatMap(execute)
      case _ => Effect[F].unit
    }
    Effect[F].uncancelable {
      Effect[F].delay(transition(LegacySessionMachine.Event.Retire(cause))).flatMap(execute).recoverF { case error =>
        Effect[F].delay(transition(LegacySessionMachine.Event.Failed)).flatMap(_ => Effect[F].fail(error))
      }
    }
  }

  /**
   * An attach without a view: it failed, or its stored state reads as no
   * state. The view, if there is one, is closed and its extensions are
   * destroyed. Nothing has reached the browser, so the state the page was
   * rendered with is written back: the next attach must not trust a state the
   * browser never saw. Every waiting attach gets the error, or `Unreadable`.
   */
  private def abandon(stateStorage: StateStorage[F, S]): F[Unit] = {
    // The table entry is left alone here. This attach fills it, and the fill
    // ends with the error or with `Unreadable`: the table then gives it to
    // every attach that waits. An entry that is failed or removed before the
    // fill has ended is written again when it ends, and it would stay.
    created.get() match {
      case Some(view) => retire(view, LegacySessionMachine.Cause.Abandoned)(view.restore, () => Effect[F].unit)
      // Nothing was built, so nothing is retired. The machine still learns
      // that this attach was rolled back. In a storage that is local to this
      // process the state goes: this attach holds the place of the session in
      // the table of views, so no other attach reads it meanwhile. A WebSocket
      // that comes again takes it back from the for-deletion cache of the
      // default storage; a poll that comes again is told to reload.
      case None =>
        // A removal that fails is reported, as in a retirement: the attach
        // keeps its own error.
        Effect[F].delay(transition(LegacySessionMachine.Event.NothingBuilt(removesState = stateStorage.localToProcess))).flatMap {
          case LegacySessionMachine.Command.RemoveState => attempt(Effect[F].delay(stateStorage.remove(qsid.deviceId, qsid.sessionId)))
          case _                                        => Effect[F].unit
        }
    }
  }

  private def awaitDisconnect(owned: Boolean): F[Unit] = {
    val idle = new AtomicReference(Option.empty[Scheduler.JobHandler[F, Unit]])
    def cancelTimer(): F[Unit] =
      Effect[F].delayAsync(idle.getAndSet(None).fold(Effect[F].unit)(_.cancel()))

    val consumed: F[Unit] = Effect[F].promise[Unit] { cb =>
      val invoked = new AtomicBoolean(false)
      def invokeOnce(reason: String): Either[Throwable, Unit] => Unit = (x: Either[Throwable, Unit]) =>
        if (invoked.compareAndSet(false, true)) {
          // Only the winner can complete the close signal.
          reporter.debug(s"Session $qsid closed due $reason")
          cb(x)
        }

      def handleCommunicationTimeout(): F[Unit] = {
        def createTimeout[A](stream: Stream[F, A]): F[Unit] =
          scheduleIdle {
            invokeOnce("session idle timeout")(Right(()))
            if (owned) Effect[F].unit else stream.cancel()
          }.map { timer =>
            // Shutdown can win while scheduling the first timer or its replacement.
            val installed = Some(timer)
            idle.set(installed)
            if (owned && invoked.get() && idle.compareAndSet(installed, None)) timer.unsafeCancel()
          }

        // Every element of `in` is a sign of life and resets the timer.
        def watch[A](in: Stream[F, A]): F[Unit] =
          for {
            _ <- createTimeout(in)
            _  = reporter.debug(s"Create idle timeout for $qsid")
            _ <- in.foreach { _ =>
                   reporter.debug(s"Reset idle timeout for $qsid")
                   cancelTimer() *> createTimeout(in)
                 }
          } yield ()

        // A WebSocket view lives while its messages come. A poll's view
        // lives while its page makes progress: a page that sends heartbeats
        // and clicks but never moves its cursor does not keep it.
        activity match {
          case Some(progress) => watch(progress)
          case None           => incomingHub.newStream().flatMap(watch(_))
        }
      }

      if (!owned) handleCommunicationTimeout().runAsyncForget
      else handleCommunicationTimeout().runAsync {
        case Left(error) => invokeOnce("idle watch failed")(Left(error))
        case Right(_)    => ()
      }
      incomingConsumed.runAsync(invokeOnce("due connection close"))
    }

    consumed
      .recover {
        case _: CancellationException => ()
        case error => reporter.error("Legacy connection closed with an error", error)
      }
      .flatMap(_ => Effect[F].delay(transition(LegacySessionMachine.Event.ConnectionClosed)))
      .flatMap { _ =>
        if (owned) attempt(cancelTimer()) *> activity.fold(Effect[F].unit)(in => attempt(in.cancel()))
        else Effect[F].unit
      }
  }

  private def handleAppOrWsOutgoingCloseOrTimeout(view: View): F[Unit] =
    awaitDisconnect(owned = false)
      // Retire only when this attach has registered the view or rolled it
      // back. So the registry never forgets a view that is registered
      // afterwards, which would keep a retired view for good.
      .flatMap(_ => apps.settled(qsid))
      .flatMap(_ => retire(view, LegacySessionMachine.Cause.Disconnected)(() => Effect[F].unit, () => apps.remove(qsid)))

  private def create(stateStorage: StateStorage[F, S]): F[RegisteredView[App]] = {
    reporter.debug(s"Create session $qsid")
    for {
      stateManager      <- stateStorage.get(qsid.deviceId, qsid.sessionId)
      maybeInitialState <- stateManager.read[S](avocet.Id.TopLevel)
      // Top level state should exist. See 'initAppState'.
      registered <- maybeInitialState match {
        case Some(initialState) =>
          val remove = () => Effect[F].delay(stateStorage.remove(qsid.deviceId, qsid.sessionId))
          build(stateManager, initialState, None, remove)
            .map(app => RegisteredView.View(app): RegisteredView[App])
        case None =>
          // The state is there and reads as no state, as the Java codec answers
          // for a stream whose serial version changed or whose field cannot
          // hold its value; or it was removed since the look into the storage.
          // The page is told to reload (ADR 0006). A repository storage drops
          // its copy; the stored entry is treated as for any failed attach.
          Effect[F].delay(stateStorage.evict(qsid.deviceId, qsid.sessionId, stateManager))
            .flatMap(_ => abandon(stateStorage)).map(_ => RegisteredView.Unreadable: RegisteredView[App])
      }
    } yield registered
  }

  private def build(
    stateManager: StateManager[F],
    initialState: S,
    owner: Option[PageOwner[F]],
    remove: () => F[Unit]
  ): F[App] =
    for {
      in      <- incomingHub.newStream()
      frontend = new Frontend[F](
                   owner.fold(in)(check => in.mapAsync(message => check(message))),
                   config.heartbeatLimit,
                   connectionId = page.map(ConnectionId.fromUuid),
                   beforeUserCallback = owner.map(check => () => check(())),
                   outputAdmission = owner,
                   resumes = transport == PollAdmissionMachine.Transport.Poll
                 )
      extensions = Option.when(config.extensions.nonEmpty) {
                     val checks = owner.map { check =>
                       new ExtensionRuntime.Checks[F, S, M] {
                         // A queued delivery can outlive its owner. Stop the
                         // extension without reporting the loss a second time.
                         private def requireOwner(): F[Unit] = check(()).recoverF {
                           case error: StateRepository.Rejected if error.reason == Rejection.Lost =>
                             Effect[F].fail(new SessionAccessDenied)
                         }
                         def state(value: S): F[Unit]   = requireOwner()
                         def message(value: M): F[Unit] = requireOwner()
                       }
                     }
                     // Extension callbacks have their own scheduling and rejection contract.
                     new ExtensionRuntime[F, S, M](config.extensions, reporter, extensionBound, checks)(
                       using Effect[F], config.executionContext
                     )
                   }
      app <- Effect[F].delay(new ApplicationInstance[F, S, M](
              qsid,
              frontend,
              stateManager,
              initialState,
              config.document,
              config.rootPath,
              config.router,
              createMiscProxy = (rc, k) => pageService.setupStatefulProxy(rc, qsid, k, owner.map(_.page)),
              scheduler,
              reporter,
              config.recovery,
              config.delayedRender,
              timerSettings = config.timerSettings,
              observer = extensions,
              allowSessionRenderFiles = owner.isEmpty
            )).recoverF { case error: DevMode.InvalidSavedRenderContext =>
              frontend.close().recover { case cleanupError => error.addSuppressed(cleanupError); () }
                .flatMap(_ => Effect[F].fail(error))
            }
      view = View(frontend, app, extensions, () => stateManager.write(avocet.Id.TopLevel, initialState), remove)
      // From here a failed attach rolls the view back. See attachOrReload.
      _ <- Effect[F].delay(created.set(Some(view)))
      // The watcher waits for the connection to close, and then for this
      // attach to settle. So it never retires a view that is half attached.
      _ <- owner match {
             case Some(check) => check(())
             case None        => Effect[F].start(handleAppOrWsOutgoingCloseOrTimeout(view)).unit
           }
      _ <- app.initialize()
      // The state this instance was created with is the admitted state. A
      // failed setup fails the attach. So does a connection that closes
      // during setup: the remaining extensions are not set up.
      _ <- extensions.fold(Effect[F].unit) { runtime =>
             reporter.debug("Extensions init")
             runtime
               .setup(
                 app.topLevelComponentInstance.browserAccess,
                 initialState,
                 () =>
                   if (LegacySessionMachine.connectionClosed(lifecycle.get())) Effect[F].fail[Unit](new ExtensionRuntime.SetupAborted)
                   else owner.fold(Effect[F].unit)(check => check(()))
               )
               .flatMap(_ => runtime.start())
           }
    } yield app

  // Canceling this connection's input is the legacy close signal. Keep the
  // thunk lazy: eager effects would otherwise drop the stream at construction.
  //
  // Who may have the output of the view: see PollAdmissionMachine.output. A
  // view that a poll built is the one whose frontend resumes, and this attach
  // built it when its own `create` made it.
  private def attached(app: App): F[SessionStart[F]] = {
    val owner = if (app.frontend.resuming) PollAdmissionMachine.Transport.Poll else PollAdmissionMachine.Transport.WebSocket
    val built = created.get().exists(_.app eq app)
    def leave(start: SessionStart[F]): F[SessionStart[F]] =
      Effect[F].delayAsync(incomingStream.cancel()).recover { case _ => () }.map(_ => start)
    PollAdmissionMachine.output(owner, built, transport) match {
      case PollAdmissionMachine.Output.Owns if transport == PollAdmissionMachine.Transport.Poll =>
        val frames = app.frontend.outgoingFrames
        // The delivery runs it when the frames end. The input is cancelled
        // through its managed stream: a view whose input failed reads it no
        // more, so only that cancel tells the watcher, and the view retires.
        val release = () =>
          managedIncomingStream.cancel().recover { case _ => () } *>
            frames.cancel().recover { case _ => () }
        Effect[F].pure(SessionStart.Owned(frames, release))
      case PollAdmissionMachine.Output.Owns | PollAdmissionMachine.Output.Shared =>
        val outgoing = app.frontend.outgoingMessages
        val release = () =>
          incomingStream.cancel().recover { case _ => () } *>
            outgoing.cancel().recover { case _ => () }
        Effect[F].pure(SessionStart.Attached(outgoing, release))
      case PollAdmissionMachine.Output.Refused => leave(SessionStart.Refused())
      case PollAdmissionMachine.Output.Reload  => leave(SessionStart.Reload())
    }
  }

  private def attachOrReload(stateStorage: StateStorage[F, S]): F[SessionStart[F]] =
    // The attach runs to its end, also when the request is cancelled: it
    // registers the view or it rolls the view back. The close watcher waits
    // for that.
    Effect[F].uncancelable {
      apps.getFill(qsid) {
        Effect[F].delayAsync(create(stateStorage)).recoverF {
          case error: DevMode.InvalidSavedRenderContext =>
            // Settle all current waiters and retain a terminal failure for this old
            // session. Removing the entry would let a reconnect trust the stale DOM.
            apps.fail(qsid, error).flatMap(_ => Effect[F].fail(error))
          case error =>
            abandon(stateStorage).flatMap(_ => Effect[F].fail(error))
        }
      }.flatMap { registered =>
        registered match {
          case RegisteredView.Unreadable => published().map(_ => registered)
          case _                         => Effect[F].pure(registered)
        }
      }.recoverF { case error => published().flatMap(_ => Effect[F].fail(error)) }
    }.flatMap {
      case RegisteredView.View(app) => attached(app)
      case RegisteredView.Unreadable =>
        // As for a missing state (ADR 0006), also for every attach that waited
        // for this one. A read that fails stays an error. A warning, with no
        // ids: a state type that never reads back reloads every page.
        reload(reporter.warning("A stored state cannot be read; the page is told to reload"))
    }.recoverF { case error: DevMode.InvalidSavedRenderContext =>
      reload(reporter.error(error.getMessage, error))
    }

  // The fill has ended, and every attach that waited for it has its error or
  // its answer. An attach that was rolled back leaves nothing behind, so its
  // end must not answer the attaches that come later: the page reconnects,
  // and that attach builds a view of its own. Only the attach that rolled
  // back takes the entry out, once, and in the same step that a cancelled
  // request cannot split. The machine knows which attach that is. An attach
  // that only waited, and a terminal failure such as an invalid render
  // context, leave it.
  private def published(): F[Unit] =
    if (transition(LegacySessionMachine.Event.Published) == LegacySessionMachine.Command.Forget) apps.remove(qsid)
    else Effect[F].unit

  /**
   * Tells the page to reload. Like every rejected session, it releases its
   * input. The report is best effort: a reporter that throws neither keeps the
   * input open nor stops the answer. Nor does a cancel that fails or throws.
   */
  private def reload(report: => Unit): F[SessionStart[F]] =
    Effect[F].delay(report).recover { case _ => () } *>
      Effect[F].delayAsync(incomingStream.cancel()).recover { case error =>
        reporter.error(s"Unable to close session $qsid that is told to reload", error)
      }.map(_ => SessionStart.Reload[F](): SessionStart[F])

  private def withRecord(freshPages: FreshPageRegistry[F, S])(attach: => F[SessionStart[F]]): F[SessionStart[F]] =
    if (PollAdmissionMachine.goesOn(transport, freshPages.claim(qsid, transport))) attach
    else
      // A poll goes on only for a page that this server rendered and that
      // nothing has claimed in its lifetime. A record whose state is being
      // removed refuses every attach.
      reload(reporter.debug(s"No fresh page for $qsid; the page is told to reload"))

  /**
   * A transport waits only for readiness. The child owns the store claim
   * through the logical input's end or idle timeout, including socket gaps.
   * The store arbitrates first attach across transports and servers.
   */
  def startOwned(pages: PageStore[F], ref: PageRef): F[SessionStart[F]] = Effect[F].uncancelable {
    import LegacySessionMachine.{Setup, Timeout}
    val F     = Effect[F]
    val ready = AsyncTable.unsafeCreateEmpty[F, Unit, SessionStart[F]]
    val setup = new StateCell[Setup[() => F[Unit]]](Setup.Waiting)
    def refuse = ready.putEither((), Right(SessionStart.Reload[F]()), silent = true)

    def cleanup(): F[Unit] = F.delayAsync {
      created.get() match {
        case Some(view) =>
          service.ownedApps.get(ref).filter(_._2 eq view.app).foreach(entry => service.ownedApps.remove(ref, entry))
          retire(view, LegacySessionMachine.Cause.Disconnected)(() => F.unit, () => F.unit)
        case None => F.unit
      }
    }

    def timeout: F[Unit] = F.delay(setup.modify(LegacySessionMachine.timeout)).flatMap {
      case Timeout.Ignore => F.unit
      case Timeout.Reload => refuse
      case Timeout.Release(cancel) =>
        attempt(cancel()) *> refuse *> attempt(cleanup())
    }

    def serve(owner: PageOwner[F]): F[Unit] = F.delayAsync {
      owner.view.manager.read[S](avocet.Id.TopLevel).flatMap {
        case None => F.delay(reporter.warning("A stored state cannot be read; the page is told to reload"))
        case Some(state) =>
          for {
            _     <- owner(())
            app   <- build(owner.view.attachedManager, state, Some(owner), () => F.unit)
            start <- attached(app)
            _     <- owner(())
            won   <- F.delay(setup.modify(LegacySessionMachine.publish))
            _ <- if (!won) F.unit
                 else F.delay {
                   require(service.ownedApps.putIfAbsent(ref, owner -> app).isEmpty)
                 } *> ready.put((), start) *> awaitDisconnect(owned = true)
          } yield ()
      }
    }

    // The setup deadline cannot retire a published view. Cancelling its
    // managed input wakes the owner even before it starts waiting for EOF.
    def stopView = attempt(managedIncomingStream.cancel()) *> timeout
    val stop = () => stopView.runAsyncForget
    def forget = F.delay(pages.removeShutdownListener(stop))

    // The setup deadline can cancel a pending claim as well as a live
    // owner. Losing this view between physical connections must also
    // wake its logical input, even if nobody is pulling the frontend.
    val attachment = new PageStore.Setup[F] {
      def begin(cancel: () => F[Unit]): Boolean = setup.modify(LegacySessionMachine.claimed(_, cancel))
      def lost(): Unit = stop()
    }

    // The store finalizer revokes this exact owner before application
    // teardown. Remote release can settle independently on its worker.
    def run(): F[Unit] = F.guarantee(
      F.delayAsync {
        if (setup.get != Setup.Waiting) F.unit
        else pages.attach(ref, attachment)(view => serve(new PageOwner(ref, view))).unit
      }.recoverF {
        case error: StateRepository.Rejected if error.reason == Rejection.Lost => F.unit
        case error => ready.putEither((), Left(error), silent = true)
      }
    )(forget *> refuse *> attempt(cleanup()))

    // Include time queued on the application executor. A dispatched timer
    // that loses to publication can no longer release the view.
    def launch = service.scheduleRequired(timeout).flatMap { timer =>
      F.guarantee(F.delayAsync(F.start(run())).flatMap(_ => ready.get(())))(attempt(timer.cancel()))
    }

    if (!pages.onShutdown(stop)) F.pure[SessionStart[F]](SessionStart.Reload())
    else F.delayAsync(launch).flatMap {
      case live: SessionStart.Owned[F] => F.pure[SessionStart[F]](live)
      // A timeout may leave a child queued indefinitely.
      case other => forget.as(other)
    }.recoverF { case error =>
      // A runtime can report a failed launch after dispatching the child.
      forget *> attempt(stopView) *> F.fail(error)
    }
  }

  def start(stateStorage: StateStorage[F, S], freshPages: FreshPageRegistry[F, S]): F[SessionStart[F]] = {
    // The claim of the record, the look into the storage and the attach are
    // steps of one effect: a throw on the way is a failed effect that the
    // caller sees, and a cancelled request cannot stop it between the claim
    // and the attach, which would leave a state without record or view.
    def attach = stateStorage.exists(qsid.deviceId, qsid.sessionId) flatMap {
      case true =>
        // State exists because it was created on static page
        // rendering phase (see ServerSideRenderingService)
        attachOrReload(stateStorage)
      case false =>
        // An unguarded attach never builds a state. Its request is the bridge
        // request, which matches no route of the application, so a state built
        // from it would show another page than the one in the browser. The
        // state is missing after a restart, after a removal, or with a storage
        // over a repository after the view before retired. The page is told to
        // reload: it is rendered again from its own address, under a new
        // session. ADR 0006 records this decision, its cost and when to
        // revisit it.
        reload {
          Metrics.MissingStateReloads.update(_ + 1)
          reporter.debug(s"State is missing for $qsid; the page is told to reload")
        }
    }
    Effect[F].uncancelable(Effect[F].delayAsync(withRecord(freshPages)(attach)))
  }
}
