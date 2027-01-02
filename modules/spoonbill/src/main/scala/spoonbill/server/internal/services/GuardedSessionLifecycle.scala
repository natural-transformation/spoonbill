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
import spoonbill.web.Request.Head

import spoonbill.effect.{AsyncTable, Effect, LateHandleMachine, Scheduler, Stream}
import spoonbill.internal.{ApplicationInstance, ExtensionRuntime, Frontend, SensitiveAuthorization}
import spoonbill.server.{ApplicationStateInitialization, SessionAccessControl, SessionAccessDenied, SessionGuard}
import spoonbill.snapshot.ViewSnapshotSession
import spoonbill.state.{GuardedStateManager, PresentationStore, StateDeserializer, StateManager, StateSerializer, StateStorage}
import spoonbill.state.ownership.{GuardedPage, GuardedPageStore, StateRepository}
import spoonbill.state.ownership.StorageProtocol.Rejection

/** Owns the handles and state-machine interpreter for a single guarded attachment. */
private[services] final class GuardedSessionLifecycle[F[_]: Effect, S: StateSerializer: StateDeserializer, M](
  service: SessionsService[F, S, M],
  qsid: Qsid,
  rh: Head,
  incoming: Stream[F, String],
  access: SessionAccessControl[F, S],
  storage: Either[PresentationStore[F, S], GuardedPage[F]],
  cleanupStorage: Option[StateStorage[F, S]],
  freshPages: Option[FreshPageRegistry[F, S]],
  host: Option[GuardedPageStore[F]] = None
) {
  import service.{App, Extensions, applicationRequest, apps, claimAttachment, config, extensionBound, pageService,
    recordRemovalFailure, releaseAttachment, reporter, required, retryStorageRemoval, scheduler, scheduleDrainWarning,
    unsafeScheduleIdle}
  import SessionsService.MissingLocalView
  import reporter.Implicit

  private given scala.concurrent.ExecutionContext = service.viewExecutionContext
  private val page = storage.toOption
  private val remote = host.exists(_.remote)
  require(page.forall(p => p.page.key == qsid.viewKey && cleanupStorage.isEmpty && freshPages.isEmpty))

  private val connectionId      = ConnectionId.fromUuid(UUID.randomUUID())
  private val lifecycle = new AtomicReference(GuardedSessionMachine.State())
  private val terminal          = AsyncTable.unsafeCreateEmpty[F, Unit, Unit]
  private val ready             = AsyncTable.unsafeCreateEmpty[F, Unit, Unit]
  private final case class HeldGuard(state: LateHandleMachine.State, value: Option[SessionGuard[F, S]])
  private val guardRef         = new AtomicReference(HeldGuard(LateHandleMachine.State.Waiting, None))
  private val appRef           = new AtomicReference(Option.empty[App])
  private val frontendRef      = new AtomicReference(Option.empty[Frontend[F]])
  private val managerRef       = new AtomicReference(Option.empty[GuardedStateManager[F, S]])
  private val extensionsRef    = new AtomicReference(Option.empty[Extensions])
  private val idleTimer        = new AtomicReference(Option.empty[Scheduler.JobHandler[F, Unit]])

  @tailrec private def transition(event: GuardedSessionMachine.Event): GuardedSessionMachine.Command = {
    val before = lifecycle.get()
    val (next, command) = GuardedSessionMachine.step(before, event)
    if (next eq before) command
    else if (lifecycle.compareAndSet(before, next)) command
    else transition(event)
  }

  // Register inside the detached acquisition, before required publishes its
  // result. A canceled waiter can finish teardown while open/resume is pending.
  // The late guard then closes here rather than being handed to that waiter.
  private def registerGuard(guard: SessionGuard[F, S]): F[SessionGuard[F, S]] = Effect[F].delay {
    @tailrec def install(): Boolean = {
      val before          = guardRef.get()
      val (next, command) = LateHandleMachine.step(before.state, LateHandleMachine.Event.Install)
      if (command == LateHandleMachine.Command.CancelIncoming) false
      else if (guardRef.compareAndSet(before, HeldGuard(next, Some(guard)))) true
      else install()
    }
    if (!install()) Effect[F].delayAsync(guard.close()).runAsyncForget
    guard
  }
  @tailrec private def takeGuard(): Option[SessionGuard[F, S]] = {
    val before          = guardRef.get()
    val (next, command) = LateHandleMachine.step(before.state, LateHandleMachine.Event.Finish)
    if (command == LateHandleMachine.Command.Ignore) None
    else if (guardRef.compareAndSet(before, HeldGuard(next, None))) before.value
    else takeGuard()
  }

  private def requireLive(): F[Unit] = {
    def check = Effect[F].delay(if (!GuardedSessionMachine.live(lifecycle.get())) throw new SessionAccessDenied)
    page.fold(check)(owner => owner.live.flatMap(live => if (live) check else Effect[F].fail(new SessionAccessDenied)))
  }

  // The owner can expire between a liveness check and the storage operation.
  private def withOwner[A](operation: => F[A]): F[A] =
    if (page.isEmpty) operation
    else Effect[F].delayAsync(operation).recoverF {
      case rejected: StateRepository.Rejected if rejected.reason == Rejection.Lost =>
        Effect[F].fail(new SessionAccessDenied)
      case _: StateRepository.UnreadableComponentState if remote =>
        Effect[F].fail(new SessionAccessDenied)
    }

  private def readRoot(manager: StateManager[F]): F[Option[S]] =
    withOwner(manager.read[S](avocet.Id.TopLevel))

  // The slot belongs to the attach before it owns any state. Seal it even
  // when a timeout or cancellation precedes construction of the manager.
  private def releasePage(): F[Unit] = page.fold(Effect[F].unit)(owner => attempt(owner.release()))
  private val shutdown: () => Unit = () => stop(GuardedSessionMachine.Event.Signal).runAsyncForget
  private def stopExtensions(): F[Unit] = attempt(Effect[F].delay(extensionsRef.get().foreach(_.stop())))
  private def stopComponents(): F[Unit] = attempt(Effect[F].delay(appRef.get().foreach(_.closeAdmission())))

  // Only the attaching fiber installs resources and publishes the view.
  // Its remote setup waits are sequential. The one setup deadline can
  // end the current wait even if JDBC or the reply executor is stalled.
  private val waiting = new AtomicReference(Option.empty[() => Unit])
  private def setupWait[A](operation: => F[A]): F[A] =
    if (!remote) operation
    else Effect[F].promiseF[A] { resume =>
      val abort = Some(() => resume(Left(new SessionAccessDenied)))
      def finish(answer: Either[Throwable, A]): Unit =
        if (waiting.compareAndSet(abort, None)) resume(answer)
      def active = GuardedSessionMachine.settingUp(lifecycle.get())
      waiting.set(abort)
      if (!active) Effect[F].delay(finish(Left(new SessionAccessDenied)))
      else service.dispatchRequired[A](
        if (active) operation else Effect[F].fail(new SessionAccessDenied)
      )(finish)
    }

  private def stop(event: GuardedSessionMachine.Event): F[Unit] =
    if (!remote) signal(event)
    else Effect[F].uncancelable {
      // Claim the waiter before release can complete a claim or a pending
      // edit inline. Resume it after fencing, even for a repeated signal.
      Effect[F].delay {
        val command = transition(event)
        (command, waiting.getAndSet(None))
      }.flatMap { case (command, abort) =>
        Effect[F].guarantee(notifyOwner(command))(Effect[F].delay(abort.foreach(_())))
      }
    }

  // An input close can precede the terminal watcher. A guard denial
  // closes the input too, but must return its original error to setup.
  private def disconnected(): F[Unit] =
    if (remote && GuardedSessionMachine.settingUp(lifecycle.get())) stop(GuardedSessionMachine.Event.Signal)
    else signal()

  private def notifyOwner(command: GuardedSessionMachine.Command): F[Unit] =
    command match {
      case GuardedSessionMachine.Command.Signal =>
        // A setup in progress has no terminal watcher yet. Fence it now,
        // leaving ordered local cleanup with the attaching fiber.
        if (page.isEmpty) terminal.put((), ())
        else stopExtensions() *> stopComponents() *>
          Effect[F].delay(transition(GuardedSessionMachine.Event.Deny)) *> releasePage() *> terminal.put((), ())
      case _ => Effect[F].unit
    }

  private def signal(event: GuardedSessionMachine.Event = GuardedSessionMachine.Event.Signal): F[Unit] = {
    def notify = Effect[F].delay(transition(event)).flatMap(notifyOwner)
    if (page.nonEmpty) Effect[F].uncancelable(notify) else notify
  }
  private def touch(): F[Unit] = Effect[F].delay {
    if (GuardedSessionMachine.live(lifecycle.get())) {
      val timer = unsafeScheduleIdle(disconnected())
      val installed: Option[Scheduler.JobHandler[F, Unit]] = Some(timer)
      idleTimer.getAndSet(installed).foreach(_.unsafeCancel())
      // Teardown may finish before scheduling returns its handle. Claim only
      // this installation: cleanup or a later rearm may already own it.
      if (!GuardedSessionMachine.live(lifecycle.get()) && idleTimer.compareAndSet(installed, None))
        timer.unsafeCancel()
    }
  }
  private val monitored = new Stream[F, String] {
    def pull(): F[Option[String]] = incoming
      .pull()
      .flatMap {
        case None => disconnected().as(None)
        // The store can stop before its shutdown notification reaches this
        // view. End input on that decision, without swallowing failures of
        // the transport, the owner check itself or the idle timer.
        case some => page.fold(touch().as(some)) { owner =>
          owner.live.flatMap {
            case true if GuardedSessionMachine.live(lifecycle.get()) => touch().as(some)
            case _ => disconnected().as(None)
          }
        }
      }
      .recoverF { case error => disconnected().flatMap(_ => Effect[F].fail(error)) }
    def cancel(): F[Unit] =
      if (page.isEmpty) incoming.cancel().recover { case _ => () }.flatMap(_ => signal())
      else disconnected() *> Effect[F].delayAsync(incoming.cancel()).recover { case _ => () }
  }
  private def attempt(operation: => F[Unit]): F[Unit] = Effect[F].delayAsync(operation).recover { case error =>
    reporter.error("Guarded session cleanup failed", error)
  }
  private def deny(error: Throwable): F[Unit] =
    Effect[F]
      .delay(transition(GuardedSessionMachine.Event.Deny))
      .flatMap(_ => if (page.nonEmpty) signal() else Effect[F].unit)
      .flatMap(_ => frontendRef.get().fold(monitored.cancel())(_.close()))
      .flatMap(_ => signal())
      .flatMap(_ => Effect[F].fail(error))
  private def checkGuard(operation: => F[Unit]): F[Unit] = {
    // A remote setup can already have closed its guard while this check
    // was still queued on the application executor.
    val check = if (remote) whileOwned(operation)
                else requireLive().flatMap(_ => required(operation)).flatMap(_ => requireLive())
    check.recoverF { case error => deny(error) }
  }
  private def authorize(guard: SessionGuard[F, S], state: S): F[Unit] =
    checkGuard(guard.authorize(state))
  // One fresh authority observation for several presentations, such as the
  // current and the produced or candidate presentation of one operation.
  private def authorizeAll(guard: SessionGuard[F, S], states: List[S]): F[Unit] =
    checkGuard(guard.authorizeEach(states))
  // A queued top-level write paired with a snapshot session that skips unchanged
  // projections. Its observation is a guard call like authorizeAll; the
  // snapshot write that follows fails like any other persistence failure.
  private def observedWrite(write: spoonbill.server.ObservedRootWrite[F, S], current: S, candidate: S): F[Unit] =
    requireLive()
      .flatMap(_ => required(write.observe(current, candidate)))
      .flatMap(receipt => requireLive().as(receipt))
      .recoverF { case error => deny(error).flatMap(_ => Effect[F].fail(error)) }
      .flatMap(receipt => saveSnapshot(write.commit(receipt, candidate)))

  private final class OutputAuthorization(raw: StateManager[F], guard: SessionGuard[F, S]) {
    private def current: F[S] = readRoot(raw).flatMap {
      case Some(value) => Effect[F].pure(value)
      case None        => Effect[F].fail(new SessionAccessDenied)
    }
    private def admit[A](policy: spoonbill.server.SessionOutputAdmission[F, S], produced: S, output: A): F[A] =
      requireLive()
        .flatMap(_ => current)
        .flatMap { state =>
          required(policy(output, produced, state))
        }
        .flatMap(value => requireLive().as(value))
        .recoverF { case error => deny(error).flatMap(_ => Effect[F].fail(error)) }

    def producer(state: S): () => F[Unit] = guard.outputAdmission match {
      case None => () => authorize(guard, state)
      case Some(policy) =>
        new Frontend.FusedOutputAuthorization[F] {
          def apply(): F[Unit]          = authorize(guard, state)
          def apply[A](output: A): F[A] = admit(policy, state, output)
        }
    }
    def capture(): F[() => F[Unit]] = current.map(producer)
    val admission: Option[Frontend.OutputAdmission[F]] = guard.outputAdmission.map { policy =>
      new Frontend.OutputAdmission[F] {
        def apply[A](output: A): F[A] = current.flatMap(state => admit(policy, state, output))
      }
    }
  }

  // The cleanup runs once, and to its end. It claims its turn before it does
  // anything. If a cancelled request could stop it halfway, nobody would
  // finish it: the next caller finds the turn taken and returns. The
  // extensions that are set up would not be destroyed, and a setup that
  // returns late would keep its handlers. So a cancellation waits until the
  // cleanup is done, as it does when a legacy view is retired.
  private def cleanup(): F[Unit] = Effect[F].uncancelable {
    Effect[F].delay {
      lifecycle.synchronized(transition(GuardedSessionMachine.Event.BeginCleanup))
    }.flatMap(teardown).recoverF { case error =>
      Effect[F].delay(transition(GuardedSessionMachine.Event.CleanupFailed)).flatMap(_ => Effect[F].fail(error))
    }
  }

  /** Warn once while an admitted write holds the local attachment.
    * Timer cancellation prevents a settled drain from retaining the lifecycle until the deadline.
    */
  private def drainWrites(manager: GuardedStateManager[F, S]): F[Unit] = Effect[F].delayAsync {
    val settledOrReported = new AtomicBoolean()
    scheduleDrainWarning {
      Effect[F].delay {
        if (settledOrReported.compareAndSet(false, true))
          reporter.warning("event=guarded_cleanup_stalled stage=DrainWrites threshold_ms=10000 attachment_fenced=true")
      }
    }.map(Some(_)).recover { case scala.util.control.NonFatal(_) => None }.flatMap { timer =>
      Effect[F].guarantee(Effect[F].delayAsync(manager.closeAndDrain()))(
        Effect[F].delay {
          settledOrReported.set(true)
          timer.foreach(_.unsafeCancel())
        }
      )
    }
  }

  /** Advance only after each stage settles; an admitted-write drain has no timeout. */
  private def teardown(command: GuardedSessionMachine.Command): F[Unit] = command match {
    case GuardedSessionMachine.Command.Run(stage) =>
      import GuardedSessionMachine.Stage
      val operation: F[Unit] = stage match {
        case Stage.StopExtensions => stopExtensions()
        case Stage.StopComponents => stopComponents()
        case Stage.DenyAndStopIdle =>
          def denyAndCancel = Effect[F].delay {
            transition(GuardedSessionMachine.Event.Deny)
            idleTimer.getAndSet(None).foreach(_.unsafeCancel())
          }
          // A failed timer cancellation must not strand a store owner.
          if (page.isDefined) attempt(denyAndCancel) else denyAndCancel
        case Stage.ReleasePage =>
          releasePage() *> Effect[F].delay(host.foreach(_.removeShutdownListener(shutdown)))
        case Stage.RejectReady => attempt(ready.putEither((), Left(new SessionAccessDenied), silent = true))
        case Stage.CloseFrontend => attempt(frontendRef.get().fold(monitored.cancel())(_.close()))
        case Stage.DrainWrites => managerRef.get().fold(Effect[F].unit)(drainWrites)
        case Stage.DestroyApplication => attempt(appRef.get().fold(Effect[F].unit)(_.destroy()))
        case Stage.CloseGuard =>
          attempt(Effect[F].delay(takeGuard()).flatMap(_.fold(Effect[F].unit)(guard => required(guard.close()))))
        case Stage.DestroyExtensions => attempt(extensionsRef.get().fold(Effect[F].unit)(_.destroy()))
        case Stage.RemoveStorage =>
          // The record of the page ends with an acquired state. A state that
          // was not acquired stays, and its page waits for another attach.
          attempt(Effect[F].delay {
            freshPages.foreach(_.release(qsid, acquired = GuardedSessionMachine.ownsStorage(lifecycle.get())))
          }) *> cleanupStorage.filter(_ => GuardedSessionMachine.ownsStorage(lifecycle.get())).fold(Effect[F].unit) { storage =>
            Effect[F].delay(storage.remove(qsid.deviceId, qsid.sessionId)).recover { case error =>
              recordRemovalFailure(qsid)
              reporter.error("Guarded storage cleanup failed; retry required before restoration", error)
            }
          }
        case Stage.RemoveApplication => attempt(apps.remove(qsid))
        case Stage.ReleaseAttachment => Effect[F].delay { releaseAttachment(qsid, connectionId); () }
      }
      operation.flatMap(_ => Effect[F].delay(transition(GuardedSessionMachine.Event.Finished(stage)))).flatMap(teardown)
    case _ => Effect[F].unit
  }

  private def acquireStorage(presentation: PresentationStore[F, S]): F[StateManager[F]] = presentation match {
    case local: StateStorage.DefaultStateStorage[F, S] =>
      // Some runtimes can start the finalizer while the original work is
      // still running. Serialize only promotion and registration with BeginCleanup.
      Effect[F].delay {
        lifecycle.synchronized {
          if (!GuardedSessionMachine.settingUp(lifecycle.get())) throw new SessionAccessDenied
          val manager = local.getAtOnce(qsid.deviceId, qsid.sessionId)
          transition(GuardedSessionMachine.Event.AcquireStorage)
          manager
        }
      }
    case _ =>
      // A repository removal can delete durable data. Never claim cleanup
      // before a possibly failing read has actually returned a manager.
      presentation.get(qsid.deviceId, qsid.sessionId).map { manager =>
        transition(GuardedSessionMachine.Event.AcquireStorage)
        manager
      }
  }

  // An owned reconstruction may wait in the application executor. Check
  // inside the dispatched work as well as after each asynchronous result.
  private def whileOwned[A](operation: => F[A]): F[A] =
    required(requireLive().flatMap(_ => operation)).flatMap(value => requireLive().as(value))

  private def freshRoot(guard: SessionGuard[F, S], application: Head): F[S] = {
    def load = config.stateLoader(qsid.deviceId, application)
    def route(state: S) =
      config.router.toState.lift(application.pq).fold(Effect[F].pure(state))(f => f(state))
    for {
      loaded <- if (page.isEmpty) load else whileOwned(load)
      routed <- if (page.isEmpty) route(loaded) else whileOwned(route(loaded))
      fresh  <- if (page.isEmpty) required(guard.connected(routed)) else whileOwned(guard.connected(routed))
      _      <- authorize(guard, fresh)
    } yield fresh
  }

  private def restore(
    presentation: PresentationStore[F, S],
    guard: SessionGuard[F, S],
    snapshots: Option[ViewSnapshotSession[F, S]],
    initialization: ApplicationStateInitialization[F],
    attachMode: GuardedSessionMachine.AttachMode
  ): F[StateManager[F]] =
    if (GuardedSessionMachine.initializeBeforeRender(attachMode)) {
      // Restore only presentation onto fresh authority. A prior process's
      // arbitrary state/DOM cache is never the durable bootstrap baseline.
      for {
        application <- Effect[F].delay(applicationRequest(qsid, rh))
        fresh       <- freshRoot(guard, application)
        restored <-
          snapshots.fold(Effect[F].pure(fresh))(session => required(session.initialize(fresh)))
        _ <- authorize(guard, restored)
        manager <- snapshots match {
                     case Some(_) =>
                       Effect[F].pure(StateManager.cached[F](Map(avocet.Id.TopLevel -> restored)))
                     case None =>
                       for {
                         local <- acquireStorage(presentation)
                         _     <- local.write(avocet.Id.TopLevel, restored)
                       } yield local
                   }
        _ <- initialization match {
               case ApplicationStateInitialization.Retained() => Effect[F].unit
               case ApplicationStateInitialization.Reconstructed(acknowledge) =>
                 required(acknowledge())
             }
      } yield manager
    } else {
      presentation.exists(qsid.deviceId, qsid.sessionId).flatMap {
        case true  => acquireStorage(presentation)
        case false => Effect[F].fail(MissingLocalView)
      }
    }

  private def initializeApplication(app: App, guard: SessionGuard[F, S], rawManager: StateManager[F],
    initial: S, attachMode: GuardedSessionMachine.AttachMode, extensions: Option[Extensions]): F[Unit] = for {
    _         <- withOwner(app.initialize())
    state     <- readRoot(rawManager).map(_.getOrElse(initial))
    connected <- if (GuardedSessionMachine.initializeBeforeRender(attachMode)) Effect[F].pure(state)
                 else if (remote) whileOwned(guard.connected(state))
                 else required(guard.connected(state))
    _         <- authorize(guard, connected)
    _ <- if (GuardedSessionMachine.initializeBeforeRender(attachMode)) Effect[F].unit
         else withOwner(required(app.topLevelComponentInstance.browserAccess.transitionForce(_ => connected)))
    // The connected state is the admitted state: it passed its check above.
    // Setup stops once the connection is gone.
    _ <- extensions.fold(Effect[F].unit)(
           _.setup(
             app.topLevelComponentInstance.browserAccess,
             connected,
             () => if (GuardedSessionMachine.signalled(lifecycle.get())) Effect[F].fail[Unit](new SessionAccessDenied) else requireLive()
           ).recoverF {
             // The runtime has reported the timeout. A guarded attach that
             // does not complete in time is denied, as before.
             case _: ExtensionRuntime.TimedOut => Effect[F].fail[Unit](new SessionAccessDenied)
           }
         )
  } yield ()

  /** Output and disclosure callbacks captured for this guard and its presentation. */
  private final class GuardedOutput(rawManager: StateManager[F], guard: SessionGuard[F, S]) {
    val authorizeCurrent = () =>
        readRoot(rawManager).flatMap {
          case Some(state) => authorize(guard, state)
          case None        => deny(new SessionAccessDenied)
        }
    val outputAuthorization = guard.outputAdmission.map(_ => new OutputAuthorization(rawManager, guard))
    // Single-owner output: one fresh observation at release checks the
    // current presentation together with the one that produced the frame.
    val completeOutput = (produced: S) =>
        new Frontend.CompleteOutputAuthorization[F] {
          def apply(): F[Unit] = readRoot(rawManager).flatMap {
            case Some(current) => authorizeAll(guard, List(current, produced))
            case None          => deny(new SessionAccessDenied)
          }
        }
    val captureProducer = () =>
        outputAuthorization match {
          case Some(output) => output.capture()
          case None =>
            readRoot(rawManager).flatMap {
              case Some(state) => Effect[F].pure[() => F[Unit]](completeOutput(state))
              case None        => Effect[F].fail[() => F[Unit]](new SessionAccessDenied)
            }
        }
    val captureSensitive = guard.sensitive.map { policy => (purpose: spoonbill.core.sensitive.Purpose) =>
        for {
          produced <- readRoot(rawManager).flatMap {
                        case Some(state) => Effect[F].pure(state)
                        case None        => Effect[F].fail[S](new SessionAccessDenied)
                      }
          _        <- authorize(guard, produced)
          audience <- required(policy.authorize(purpose, produced))
        } yield SensitiveAuthorization[F](
          audience,
          () =>
            for {
              _ <- authorize(guard, produced)
              current <- readRoot(rawManager).flatMap {
                           case Some(state) => Effect[F].pure(state)
                           case None        => Effect[F].fail[S](new SessionAccessDenied)
                         }
              _                <- authorize(guard, current)
              producerAudience <- required(policy.authorize(purpose, produced))
              currentAudience  <- required(policy.authorize(purpose, current))
              _ <- Effect[F].delay {
                     if (producerAudience != audience || currentAudience != audience)
                       throw new SessionAccessDenied
                   }
              _ <- requireLive()
            } yield ()
        )
      }
  }

  private def acquirePage(
    owner: GuardedPage[F],
    opened: OpenedPage,
    mode: GuardedSessionMachine.AttachMode,
    snapshots: Option[ViewSnapshotSession[F, S]],
    hasEpoch: Boolean
  ): F[StateManager[F]] = {
    import GuardedSessionMachine.AttachMode
    def claim =
      if (GuardedSessionMachine.usesLocalStorage(mode)) owner.acquire(reconstruct = mode == AttachMode.ReconstructLocal)
      else owner.acquireProjected()
    def acquire() = claim.flatMap {
      case Right(manager) => requireLive().as(manager)
      // A stopped remote slot can answer before the shutdown listener.
      case Left(reason) if remote && (reason == Rejection.Cancelled || reason == Rejection.Lost ||
          !GuardedSessionMachine.settingUp(lifecycle.get())) =>
        Effect[F].fail[StateManager[F]](new SessionAccessDenied)
      case Left(_) => Effect[F].fail[StateManager[F]](MissingLocalView)
    }

    // Both recovery and a changed first baseline require a whole-document
    // reset. Validate the location before claiming the page.
    if (owner.recovering && !hasEpoch) Effect[F].fail(MissingLocalView)
    else if (mode == AttachMode.ReuseLocal) acquire()
    else if (!hasEpoch) Effect[F].fail(new SessionAccessDenied)
    else for {
      application <- Effect[F].delay(opened.application.getOrElse(applicationRequest(qsid, rh)))
      manager     <- acquire()
      fresh       <- freshRoot(opened.guard, application)
      restored    <- snapshots.fold(Effect[F].pure(fresh))(session => whileOwned(session.initialize(fresh)))
      _           <- withOwner(manager.write(avocet.Id.TopLevel, restored))
    } yield manager
  }

  // A snapshot save belongs to the admitted write drain. Never detach it
  // behind a setup deadline. A lost page cannot publish a late success.
  private def saveSnapshot(save: => F[Unit]): F[Unit] =
    if (page.isEmpty) save else requireLive().flatMap(_ => save).flatMap(_ => requireLive())

  private def create(opened: OpenedPage): F[SessionStart[F]] = for {
    snapshots     <- Effect[F].delay(opened.guard.viewSnapshots)
    guard          = opened.guard
    initialization = guard.applicationStateInitialization
    recoveryEpoch <- Effect[F].delay {
      if (page.isEmpty) None
      else {
        // A projected namespace can never fall back to a serialized root.
        if (service.projectedPages != snapshots.isDefined) throw new SessionAccessDenied
        val explicit = guard.ownershipEpoch
        val provider = snapshots.map(_.ownerEpoch)
        if (explicit.exists(epoch => provider.exists(_ != epoch))) throw new SessionAccessDenied
        provider.orElse(explicit)
      }
    }
    attachMode = GuardedSessionMachine.attachMode(snapshots.nonEmpty, initialization match {
                   case ApplicationStateInitialization.Retained() => false
                   case ApplicationStateInitialization.Reconstructed(_) => true
                 })
    rawManager <- storage match {
      case Left(presentation) =>
        val acquired = if (snapshots.nonEmpty && opened.localExists)
          Effect[F].delay { transition(GuardedSessionMachine.Event.AcquireStorage); () }
        else Effect[F].unit
        acquired *> restore(presentation, guard, snapshots, initialization, attachMode)
      case Right(owner) => setupWait(acquirePage(owner, opened, attachMode, snapshots, recoveryEpoch.isDefined))
    }
    initial <- setupWait(readRoot(rawManager)).flatMap {
                 case Some(state) => Effect[F].pure(state)
                 case None        => Effect[F].fail[S](new SessionAccessDenied)
               }
    _ <- setupWait(authorize(guard, initial))
    // Both initialization modes restore a projected view onto fresh state.
    // Retain its marker only after authorization and any required acknowledgement.
    _ <- page match {
      case Some(owner) if GuardedSessionMachine.initializeBeforeRender(attachMode) =>
        def accepted = initialization match {
          case ApplicationStateInitialization.Retained() => Effect[F].unit
          case ApplicationStateInitialization.Reconstructed(acknowledge) => whileOwned(acknowledge())
        }
        setupWait(accepted.flatMap(_ => owner.confirmReconstruction())).flatMap { confirmed =>
          if (confirmed) requireLive() else Effect[F].fail[Unit](new SessionAccessDenied)
        }
      case _ => Effect[F].unit
    }
    manager <- Effect[F].delay {
      val observed = guard.observedRootWrite
      def install() = {
        val value = new GuardedStateManager[F, S](
          rawManager,
          state => authorize(guard, state),
          snapshots.map(session => (state: S) => saveSnapshot(session.commit(state))),
          snapshots.map(_ => (error: Throwable) => deny(error)),
          Some(states => authorizeAll(guard, states)),
          observed.map(write => (current: S, candidate: S) => observedWrite(write, current, candidate)),
          authorizeComponentDelete = Option.when(remote && rawManager.componentEdits.isDefined) {
            (state: S) => whileOwned(guard.authorize(state))
          }
        )
        managerRef.set(Some(value))
        value
      }
      // A projected manager starts a write queue. Register it for draining
      // before cleanup can pass DrainWrites, even on an early finalizer.
      if (service.projectedPages || remote) lifecycle.synchronized {
        if (!GuardedSessionMachine.settingUp(lifecycle.get())) throw new SessionAccessDenied
        install()
      }
      else install()
    }
    output = new GuardedOutput(rawManager, guard)
    frontend = new Frontend[F](
                 monitored,
                 config.heartbeatLimit,
                 Some(connectionId),
                 Some(output.authorizeCurrent),
                 Some(() => ready.get(())),
                 Some(output.captureProducer),
                 viewRecoveryEpoch =
                   if (page.isDefined) recoveryEpoch else guard.ownershipEpoch.orElse(snapshots.map(_.ownerEpoch)),
                 captureSensitiveAuthorization = output.captureSensitive,
                 expectedActionAuthority = guard.actionAuthority,
                 outputAdmission = output.outputAuthorization.flatMap(_.admission),
                 replacementCompletion = guard.replacementCompletion,
                 bridge = config.sessionMode.bridge
               )
    _ <- Effect[F].delay(frontendRef.set(Some(frontend)))
    // One runtime owns the extensions of this view. It observes the
    // application instance from its creation. A view without extensions has
    // none: nothing is recorded, buffered or checked for it.
    extensions = Option.when(config.extensions.nonEmpty) {
                   new ExtensionRuntime[F, S, M](
                     config.extensions,
                     reporter,
                     extensionBound,
                     // These checks guard extension callbacks only.
                     Some(new ExtensionRuntime.Checks[F, S, M] {
                       // A check that cannot complete denies the view, whatever
                       // the reason. So a view never goes on without delivery.
                       private def failClosed(check: F[Unit]): F[Unit] =
                         Effect[F].delayAsync(check).recoverF { case error => deny(error) }
                       // One fresh observation for the delivered and the current presentation.
                       def state(changed: S): F[Unit] = failClosed {
                         readRoot(rawManager).flatMap {
                           case Some(current) => authorizeAll(guard, List(changed, current))
                           case None          => deny(new SessionAccessDenied)
                         }
                       }
                       def message(message: M): F[Unit] = failClosed(output.authorizeCurrent())
                     })
                   )(using Effect[F], config.executionContext)
                 }
    _ <- Effect[F].delay(extensionsRef.set(extensions))
    app =
      new ApplicationInstance[F, S, M](
        qsid,
        frontend,
        manager,
        initial,
        config.document,
        config.rootPath,
        config.router,
        (rc, k) => pageService.setupStatefulProxy(rc, qsid, k, page.map(_.page)),
        scheduler,
        reporter,
        config.recovery,
        config.delayedRender,
        Some(() => ready.get(())),
        Some(state => authorize(guard, state)),
        Some(output.outputAuthorization.fold[S => () => F[Unit]](output.completeOutput)(output => state => output.producer(state))),
        timerSettings = config.timerSettings,
        observer = extensions
      )
    _         <- Effect[F].delay(appRef.set(Some(app)))
    _ <- setupWait(initializeApplication(app, guard, rawManager, initial, attachMode, extensions))
    _ <- requireLive()
    _ <- apps.put(qsid, RegisteredView.View(app))
    // Publish before arming cleanup, so an early disconnect cannot be followed
    // by a late put resurrecting a closed app in the local registry.
    _ <- Effect[F].start(terminal.get(()).flatMap(_ => cleanup()))
    // Delivery starts with the newest state written so far.
    _ <- extensions.fold(Effect[F].unit)(_.start())
    // Teardown can reject readiness as soon as the watcher starts. Honor
    // the winner before advertising readiness to the browser.
    _ <- ready.putEither((), Right(()), silent = true)
    _ <- ready.get(())
    _ <- setupWait(frontend.readyForUserEvents())
    _ <- touch()
    // cleanup is idempotent. The thunk stays lazy so constructing the result
    // does not release a session that is about to be attached.
  } yield {
    val outgoing = page.fold(frontend.outgoingMessages) { _ =>
      frontend.outgoingMessages.mapAsync(message => requireLive().as(message))
    }
    SessionStart.Attached(outgoing, () => cleanup())
  }

  private final case class OpenedPage(guard: SessionGuard[F, S], localExists: Boolean, application: Option[Head])

  /**
   * Hold the record before reading storage. A remembered expiry bypasses the
   * guard. Once forgotten, the page goes through restart recovery. Without
   * a resume hook both paths return None so a typed error mapping cannot
   * turn the reload into a failed connection.
   */
  private def openPage(): F[Option[OpenedPage]] = {
    def open(localExists: Boolean, application: Option[Head] = None) = required[Option[OpenedPage]] {
      // The child may have waited in the application executor until after
      // the request was cancelled or the overall setup deadline fired.
      val opening =
        if (page.nonEmpty && !GuardedSessionMachine.settingUp(lifecycle.get())) None
        else if (localExists) Some(access.open(qsid, rh, connectionId))
        else access.resume(qsid, rh, connectionId)
      opening match {
        case None       => Effect[F].pure(None)
        case Some(task) => task.flatMap(registerGuard).map(guard => Some(OpenedPage(guard, localExists, application)))
      }
    }
    storage match {
      case Right(owner) if owner.recovering =>
        Effect[F].delay(applicationRequest(qsid, rh)).flatMap { head =>
          open(localExists = false, application = Some(head))
        }
      case Right(_) => open(localExists = true)
      case Left(presentation) =>
        Effect[F].delay(freshPages.forall(_.hold(qsid) != SessionRegistryMachine.FreshClaim.Releasing)).flatMap {
          case false => Effect[F].pure(None)
          case true  => presentation.exists(qsid.deviceId, qsid.sessionId).flatMap(exists => open(exists))
        }
    }
  }

  def start(): F[SessionStart[F]] = {
    // Whether this attach holds the attachment of the view, and whether it has
    // completed. In between, the attach owns everything it has created so far.

    val attach = Effect[F].delay {
      if (config.sessionIdleTimeout.toMillis <= 0 || !claimAttachment(qsid, connectionId))
        throw new SessionAccessDenied
      transition(GuardedSessionMachine.Event.Claim)
    }.flatMap { _ =>
      def setup = cleanupStorage.fold(Effect[F].unit)(retryStorageRemoval(qsid, _))
        .flatMap(_ => setupWait(openPage()))
        .flatMap[SessionStart[F]] {
          case Some(opened) => create(opened)
          case None => cleanup().map(_ => SessionStart.Reload())
        }
      val start: F[SessionStart[F]] =
        if (page.isEmpty) setup
        else if (!host.forall(_.onShutdown(shutdown))) cleanup().as(SessionStart.Reload[F](): SessionStart[F])
        else Effect[F].delay(page.foreach(_.onLoss(shutdown))).flatMap { _ =>
          service.scheduleRequired(stop(GuardedSessionMachine.Event.SetupExpired))
        }.flatMap { timer =>
          Effect[F].guarantee(Effect[F].delayAsync(setup))(attempt(timer.cancel()))
        }
      start.flatMap {
        case started: SessionStart.Attached[F] =>
          val check = if (page.nonEmpty) requireLive() else Effect[F].unit
          check.map[SessionStart[F]] { _ =>
            if (page.isEmpty) transition(GuardedSessionMachine.Event.Attach)
            else if (transition(GuardedSessionMachine.Event.PublishPage) != GuardedSessionMachine.Command.Published)
              throw new SessionAccessDenied
            started
          }
        case other => Effect[F].pure(other)
      }.recoverF[SessionStart[F]] {
        // A missing baseline can be discovered after the guard is acquired.
        // Cleanup still closes that guard; the successful recovery result is reload.
        case MissingLocalView => cleanup().map(_ => SessionStart.Reload(): SessionStart[F])
        case error =>
          cleanup() *> Effect[F].delay {
            error match {
              case snapshot: spoonbill.snapshot.ViewSnapshotException =>
                // Report only the closed error code, never a caller-supplied
                // cause, suppressed exception, view identity or projection.
                reporter.error(
                  "Guarded view snapshot setup rejected",
                  new spoonbill.snapshot.ViewSnapshotException(snapshot.error)
                )
              case _ => ()
            }
          } *> Effect[F].fail(error)
      }
    }

    // A cancelled attach has no caller left to clean up after it, and its close
    // watcher is not armed yet. So the attach cleans up itself: the view is
    // closed, and the extensions that are set up are destroyed. A setup that
    // returns afterwards finds the teardown done and destroys its handlers.
    // After a failure the cleanup has run already, and it runs only once.
    Effect[F].guarantee(attach) {
      if (GuardedSessionMachine.needsRollback(lifecycle.get())) cleanup() else Effect[F].unit
    }
  }
}
