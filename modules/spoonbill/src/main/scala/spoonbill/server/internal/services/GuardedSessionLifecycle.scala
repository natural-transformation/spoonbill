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
import spoonbill.state.{GuardedStateManager, PresentationStore, StateDeserializer, StateManager, StateSerializer, StateStorage}

/** Owns the handles and state-machine interpreter for a single guarded attachment. */
private[services] final class GuardedSessionLifecycle[F[_]: Effect, S: StateSerializer: StateDeserializer, M](
  service: SessionsService[F, S, M],
  qsid: Qsid,
  rh: Head,
  incoming: Stream[F, String],
  access: SessionAccessControl[F, S],
  presentation: PresentationStore[F, S],
  cleanupStorage: Option[StateStorage[F, S]],
  freshPages: Option[FreshPageRegistry[F, S]]
) {
  import service.{App, Extensions, applicationRequest, apps, claimAttachment, config, extensionBound, pageService,
    recordRemovalFailure, releaseAttachment, required, retryStorageRemoval, scheduler, scheduleDrainWarning, unsafeScheduleIdle}
  import SessionsService.MissingLocalView
  import config.executionContext
  import config.reporter.Implicit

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

  private def requireLive(): F[Unit] = Effect[F].delay(if (!GuardedSessionMachine.live(lifecycle.get())) throw new SessionAccessDenied)
  private def signal(): F[Unit] =
    Effect[F].delay(transition(GuardedSessionMachine.Event.Signal)).flatMap {
      case GuardedSessionMachine.Command.Signal => terminal.put((), ())
      case _ => Effect[F].unit
    }
  private def touch(): F[Unit] = Effect[F].delay {
    if (GuardedSessionMachine.live(lifecycle.get())) {
      val timer = unsafeScheduleIdle(signal())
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
        case None => signal().as(None)
        case some => touch().as(some)
      }
      .recoverF { case error => signal().flatMap(_ => Effect[F].fail(error)) }
    def cancel(): F[Unit] = incoming.cancel().recover { case _ => () }.flatMap(_ => signal())
  }
  private def attempt(operation: => F[Unit]): F[Unit] = Effect[F].delayAsync(operation).recover { case error =>
    config.reporter.error("Guarded session cleanup failed", error)
    ()
  }
  private def deny(error: Throwable): F[Unit] =
    Effect[F]
      .delay(transition(GuardedSessionMachine.Event.Deny))
      .flatMap(_ => frontendRef.get().fold(monitored.cancel())(_.close()))
      .flatMap(_ => signal())
      .flatMap(_ => Effect[F].fail(error))
  private def authorize(guard: SessionGuard[F, S], state: S): F[Unit] =
    requireLive().flatMap(_ => required(guard.authorize(state))).flatMap(_ => requireLive()).recoverF { case error =>
      deny(error)
    }
  // One fresh authority observation for several presentations, such as the
  // current and the produced or candidate presentation of one operation.
  private def authorizeAll(guard: SessionGuard[F, S], states: List[S]): F[Unit] =
    requireLive().flatMap(_ => required(guard.authorizeEach(states))).flatMap(_ => requireLive()).recoverF {
      case error => deny(error)
    }
  // A queued top-level write paired with a snapshot session that skips unchanged
  // projections. Its observation is a guard call like authorizeAll; the
  // snapshot write that follows fails like any other persistence failure.
  private def observedWrite(write: spoonbill.server.ObservedRootWrite[F, S], current: S, candidate: S): F[Unit] =
    requireLive()
      .flatMap(_ => required(write.observe(current, candidate)))
      .flatMap(receipt => requireLive().as(receipt))
      .recoverF { case error => deny(error).flatMap(_ => Effect[F].fail(error)) }
      .flatMap(receipt => write.commit(receipt, candidate))

  private final class OutputAuthorization(raw: StateManager[F], guard: SessionGuard[F, S]) {
    private def current: F[S] = raw.read[S](avocet.Id.TopLevel).flatMap {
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
    Effect[F].delay(transition(GuardedSessionMachine.Event.BeginCleanup)).flatMap(teardown).recoverF { case error =>
      Effect[F].delay(transition(GuardedSessionMachine.Event.CleanupFailed)).flatMap(_ => Effect[F].fail(error))
    }
  }

  /** Warn once while an admitted write holds retirement, but keep its owner and attachment fenced.
    * Timer cancellation prevents a settled drain from retaining the lifecycle until the deadline.
    */
  private def drainWrites(manager: GuardedStateManager[F, S]): F[Unit] = Effect[F].delayAsync {
    val settledOrReported = new AtomicBoolean()
    scheduleDrainWarning {
      Effect[F].delay {
        if (settledOrReported.compareAndSet(false, true))
          config.reporter.warning("event=guarded_cleanup_stalled stage=DrainWrites threshold_ms=10000 attachment_fenced=true")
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
        case Stage.StopExtensions => attempt(Effect[F].delay(extensionsRef.get().foreach(_.stop())))
        case Stage.StopComponents => attempt(Effect[F].delay(appRef.get().foreach(_.closeAdmission())))
        case Stage.DenyAndStopIdle => Effect[F].delay {
          transition(GuardedSessionMachine.Event.Deny)
          idleTimer.getAndSet(None).foreach(_.unsafeCancel())
        }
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
              config.reporter.error("Guarded storage cleanup failed; retry required before restoration", error)
              ()
            }
          }
        case Stage.RemoveApplication => attempt(apps.remove(qsid))
        case Stage.ReleaseAttachment => Effect[F].delay { releaseAttachment(qsid, connectionId); () }
      }
      operation.flatMap(_ => Effect[F].delay(transition(GuardedSessionMachine.Event.Finished(stage)))).flatMap(teardown)
    case _ => Effect[F].unit
  }

  private def restore(guard: SessionGuard[F, S], snapshots: Option[spoonbill.snapshot.ViewSnapshotSession[F, S]],
    initialization: ApplicationStateInitialization[F], attachMode: GuardedSessionMachine.AttachMode): F[StateManager[F]] = for {
    restoredManager <- if (GuardedSessionMachine.initializeBeforeRender(attachMode)) {
                         // Restore only presentation onto fresh authority. A prior process's
                         // arbitrary state/DOM cache is never the durable bootstrap baseline.
                         for {
                           application <- Effect[F].delay(applicationRequest(qsid, rh))
                           loaded      <- config.stateLoader(qsid.deviceId, application)
                           routed <-
                             config.router.toState.lift(application.pq).fold(Effect[F].pure(loaded))(f => f(loaded))
                           fresh <- required(guard.connected(routed))
                           _     <- authorize(guard, fresh)
                           restored <-
                             snapshots.fold(Effect[F].pure(fresh))(session => required(session.initialize(fresh)))
                           _ <- authorize(guard, restored)
                           manager <- snapshots match {
                                        case Some(_) =>
                                          Effect[F].pure(StateManager.cached[F](Map(avocet.Id.TopLevel -> restored)))
                                        case None =>
                                          for {
                                            local <- presentation.get(qsid.deviceId, qsid.sessionId)
                                            _     <- Effect[F].delay(transition(GuardedSessionMachine.Event.AcquireStorage))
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
                           case true  => presentation.get(qsid.deviceId, qsid.sessionId)
                           case false => Effect[F].fail(MissingLocalView)
                         }
                       }
    rawManager <- Effect[F].delay {
                    // get may promote a soft-closed snapshot before restoration is allowed.
                    // Track that acquisition even when authorization prevents wrapper creation.
                    if (GuardedSessionMachine.usesLocalStorage(attachMode)) transition(GuardedSessionMachine.Event.AcquireStorage)
                    restoredManager
                  }
  } yield rawManager

  private def initializeApplication(app: App, guard: SessionGuard[F, S], rawManager: StateManager[F],
    initial: S, attachMode: GuardedSessionMachine.AttachMode, extensions: Option[Extensions]): F[Unit] = for {
    _         <- app.initialize()
    state     <- rawManager.read[S](avocet.Id.TopLevel).map(_.getOrElse(initial))
    connected <- if (GuardedSessionMachine.initializeBeforeRender(attachMode)) Effect[F].pure(state) else required(guard.connected(state))
    _         <- authorize(guard, connected)
    _ <- if (GuardedSessionMachine.initializeBeforeRender(attachMode)) Effect[F].unit
         else required(app.topLevelComponentInstance.browserAccess.transitionForce(_ => connected))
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
        rawManager.read[S](avocet.Id.TopLevel).flatMap {
          case Some(state) => authorize(guard, state)
          case None        => deny(new SessionAccessDenied)
        }
    val outputAuthorization = guard.outputAdmission.map(_ => new OutputAuthorization(rawManager, guard))
    // Single-owner output: one fresh observation at release checks the
    // current presentation together with the one that produced the frame.
    val completeOutput = (produced: S) =>
        new Frontend.CompleteOutputAuthorization[F] {
          def apply(): F[Unit] = rawManager.read[S](avocet.Id.TopLevel).flatMap {
            case Some(current) => authorizeAll(guard, List(current, produced))
            case None          => deny(new SessionAccessDenied)
          }
        }
    val captureProducer = () =>
        outputAuthorization match {
          case Some(output) => output.capture()
          case None =>
            rawManager.read[S](avocet.Id.TopLevel).flatMap {
              case Some(state) => Effect[F].pure[() => F[Unit]](completeOutput(state))
              case None        => Effect[F].fail[() => F[Unit]](new SessionAccessDenied)
            }
        }
    val captureSensitive = guard.sensitive.map { policy => (purpose: spoonbill.core.sensitive.Purpose) =>
        for {
          produced <- rawManager.read[S](avocet.Id.TopLevel).flatMap {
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
              current <- rawManager.read[S](avocet.Id.TopLevel).flatMap {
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

  private def create(guard: SessionGuard[F, S], localExists: Boolean): F[SessionStart[F]] = for {
    snapshots     <- Effect[F].delay(guard.viewSnapshots)
    initialization = guard.applicationStateInitialization
    attachMode = GuardedSessionMachine.attachMode(snapshots.nonEmpty, initialization match {
                   case ApplicationStateInitialization.Retained() => false
                   case ApplicationStateInitialization.Reconstructed(_) => true
                 })
    _ <- if (snapshots.nonEmpty && localExists) Effect[F].delay { transition(GuardedSessionMachine.Event.AcquireStorage); () } else Effect[F].unit
    rawManager <- restore(guard, snapshots, initialization, attachMode)
    initial <- rawManager.read[S](avocet.Id.TopLevel).flatMap {
                 case Some(state) => Effect[F].pure(state)
                 case None        => Effect[F].fail[S](new SessionAccessDenied)
               }
    _ <- authorize(guard, initial)
    manager = new GuardedStateManager[F, S](
                rawManager,
                state => authorize(guard, state),
                snapshots.map(session => (state: S) => session.commit(state)),
                snapshots.map(_ => (error: Throwable) => deny(error)),
                Some(states => authorizeAll(guard, states)),
                guard.observedRootWrite.map(write => (current: S, candidate: S) => observedWrite(write, current, candidate))
              )
    _ <- Effect[F].delay(managerRef.set(Some(manager)))
    output = new GuardedOutput(rawManager, guard)
    frontend = new Frontend[F](
                 monitored,
                 config.heartbeatLimit,
                 Some(connectionId),
                 Some(output.authorizeCurrent),
                 Some(() => ready.get(())),
                 Some(output.captureProducer),
                 viewRecoveryEpoch = guard.ownershipEpoch.orElse(snapshots.map(_.ownerEpoch)),
                 captureSensitiveAuthorization = output.captureSensitive,
                 expectedActionAuthority = guard.actionAuthority,
                 outputAdmission = output.outputAuthorization.flatMap(_.admission),
                 replacementCompletion = guard.replacementCompletion
               )
    _ <- Effect[F].delay(frontendRef.set(Some(frontend)))
    // One runtime owns the extensions of this view. It observes the
    // application instance from its creation. A view without extensions has
    // none: nothing is recorded, buffered or checked for it.
    extensions = Option.when(config.extensions.nonEmpty) {
                   new ExtensionRuntime[F, S, M](
                     config.extensions,
                     config.reporter,
                     extensionBound,
                     // These checks guard extension callbacks only.
                     Some(new ExtensionRuntime.Checks[F, S, M] {
                       // A check that cannot complete denies the view, whatever
                       // the reason. So a view never goes on without delivery.
                       private def failClosed(check: F[Unit]): F[Unit] =
                         Effect[F].delayAsync(check).recoverF { case error => deny(error) }
                       // One fresh observation for the delivered and the current presentation.
                       def state(changed: S): F[Unit] = failClosed {
                         rawManager.read[S](avocet.Id.TopLevel).flatMap {
                           case Some(current) => authorizeAll(guard, List(changed, current))
                           case None          => deny(new SessionAccessDenied)
                         }
                       }
                       def message(message: M): F[Unit] = failClosed(output.authorizeCurrent())
                     })
                   )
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
        (rc, k) => pageService.setupStatefulProxy(rc, qsid, k),
        scheduler,
        config.reporter,
        config.recovery,
        config.delayedRender,
        Some(() => ready.get(())),
        Some(state => authorize(guard, state)),
        Some(output.outputAuthorization.fold[S => () => F[Unit]](output.completeOutput)(output => state => output.producer(state))),
        timerSettings = config.timerSettings,
        observer = extensions
      )
    _         <- Effect[F].delay(appRef.set(Some(app)))
    _ <- initializeApplication(app, guard, rawManager, initial, attachMode, extensions)
    _ <- requireLive()
    _ <- apps.put(qsid, RegisteredView.View(app))
    // Publish before arming cleanup, so an early disconnect cannot be followed
    // by a late put resurrecting a closed app in the local registry.
    _ <- Effect[F].start(terminal.get(()).flatMap(_ => cleanup()))
    // Delivery starts with the newest state written so far.
    _ <- extensions.fold(Effect[F].unit)(_.start())
    _ <- ready.put((), ())
    _ <- frontend.readyForUserEvents()
    _ <- touch()
    // cleanup is idempotent. The thunk stays lazy so constructing the result
    // does not release a session that is about to be attached.
  } yield SessionStart.Attached(frontend.outgoingMessages, () => cleanup())

  private final case class OpenedPage(guard: SessionGuard[F, S], localExists: Boolean)

  /**
   * Hold the record before reading storage. A remembered expiry bypasses the
   * guard. Once forgotten, the page goes through restart recovery. Without
   * a resume hook both paths return None so a typed error mapping cannot
   * turn the reload into a failed connection.
   */
  private def openPage(): F[Option[OpenedPage]] =
    Effect[F].delay(freshPages.forall(_.hold(qsid) != SessionRegistryMachine.FreshClaim.Releasing)).flatMap {
      case false => Effect[F].pure(None)
      case true =>
        presentation.exists(qsid.deviceId, qsid.sessionId).flatMap { localExists =>
          required[Option[OpenedPage]] {
            val opening =
              if (localExists) Some(access.open(qsid, rh, connectionId))
              else access.resume(qsid, rh, connectionId)
            opening match {
              case None       => Effect[F].pure(None)
              case Some(task) => task.flatMap(registerGuard).map(guard => Some(OpenedPage(guard, localExists)))
            }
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
      cleanupStorage.fold(Effect[F].unit)(retryStorageRemoval(qsid, _))
        .flatMap(_ => openPage())
        .flatMap[SessionStart[F]] {
          case Some(page) =>
            create(page.guard, page.localExists).map { started =>
              transition(GuardedSessionMachine.Event.Attach)
              started
            }
          case None => cleanup().map(_ => SessionStart.Reload())
        }
        .recoverF[SessionStart[F]] {
          // A missing baseline can be discovered after the guard is acquired.
          // Cleanup still closes that guard; the successful recovery result is reload.
          case MissingLocalView => cleanup().map(_ => SessionStart.Reload(): SessionStart[F])
          case error =>
            cleanup() *> Effect[F].delay {
              error match {
                case snapshot: spoonbill.snapshot.ViewSnapshotException =>
                  // Report only the closed error code, never a caller-supplied
                  // cause, suppressed exception, view identity or projection.
                  try
                    config.reporter.error(
                      "Guarded view snapshot setup rejected",
                      new spoonbill.snapshot.ViewSnapshotException(snapshot.error)
                    )
                  catch { case scala.util.control.NonFatal(_) => () }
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
