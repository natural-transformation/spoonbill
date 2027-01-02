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

package spoonbill.internal

import avocet.Id
import avocet.events.EventId
import avocet.impl.DiffRenderContext.ChangesPerformer
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import scala.annotation.{switch, tailrec}
import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.control.NonFatal
import spoonbill.Context.FileHandler
import spoonbill.core.sensitive.{PresentationId, RegionId}
import spoonbill.Metrics
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Queue, Reporter, Scheduler, Stream, StreamSortOverflowException}
import spoonbill.effect.syntax._
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.server.{FileBridgeUnavailable, SessionAccessDenied, SessionMode}
import spoonbill.web.{FormData, PathAndQuery}

/**
 * Typed interface to client side
 */
final class Frontend[F[_]: Effect](
  incomingMessages: Stream[F, String],
  heartbeatLimit: Option[Int],
  connectionId: Option[ConnectionId] = None,
  authorize: Option[() => F[Unit]] = None,
  beforeUserCallback: Option[() => F[Unit]] = None,
  captureOutputAuthorization: Option[() => F[() => F[Unit]]] = None,
  rpcSettings: Frontend.RpcSettings = Frontend.defaultRpcSettings,
  rpcDeadlineScheduler: Option[Frontend.RpcDeadlineScheduler] = None,
  viewRecoveryEpoch: Option[spoonbill.core.security.Versions.ViewOwnershipEpoch] = None,
  captureSensitiveAuthorization: Option[spoonbill.core.sensitive.Purpose => F[SensitiveAuthorization[F]]] = None,
  expectedActionAuthority: Option[AnyRef] = None,
  outputAdmission: Option[Frontend.OutputAdmission[F]] = None,
  replacementCompletion: Option[
    (
      spoonbill.auth.CommittedReplacement,
      spoonbill.action.InvocationBinding
    ) => F[spoonbill.auth.BrowserReplacementControl]
  ] = None,
  resumes: Boolean = false,
  bridge: SessionMode.Bridge = SessionMode.Bridge.HttpAndWebSocket
)(implicit
  reporter: Reporter,
  ec: ExecutionContext
) {

  import Frontend._
  import FrontendConnectionMachine as Connection

  private val actionConnectionId               = connectionId.getOrElse(ConnectionId.fromUuid(UUID.randomUUID()))
  private val connectionState                  = new AtomicReference(Connection.initial)
  private val cleanupState                     = new AtomicReference(FrontendCloseMachine.State.Unclaimed)
  private[spoonbill] def guarded: Boolean      = authorize.nonEmpty
  private[spoonbill] def recoversView: Boolean = viewRecoveryEpoch.nonEmpty

  /**
   * A view that a long-polling entry owns. Its page keeps its bridge after a
   * lost poll, so it can be behind the view: the view publishes its revision
   * and its handlers together, and runs a handler only for the display that it
   * was published with. Its frames are not wrapped: the page counts them.
   */
  private[spoonbill] def resuming: Boolean = resumes

  /** Whether user events are checked against a published revision. */
  private[spoonbill] def publishesRevisions: Boolean = recoversView || resumes
  private val renderPublication                = new Object

  private def connection: Connection.State = connectionState.get()

  @tailrec private def advanceConnection(change: Connection.State => Connection.State): Connection.State = {
    val before = connectionState.get()
    val next = change(before)
    if ((before eq next) || connectionState.compareAndSet(before, next)) next else advanceConnection(change)
  }

  @tailrec private def reserveConnection(change: Connection.State => Option[Connection.State]): Boolean = {
    val before = connectionState.get()
    change(before) match {
      case None => false
      case Some(next) =>
        if (connectionState.compareAndSet(before, next)) true else reserveConnection(change)
    }
  }

  private[spoonbill] def selectFromPublishedView[A](expected: Option[Long])(select: => A): F[A] =
    selectPublishedRevision(expected, Connection.Input.History, ObsoleteRevision.Deny)(select)

  /**
   * Browser DOM events and custom callbacks can become obsolete while a newer
   * render is in flight. Such an event fails with [[Frontend.ObsoleteBrowserEvent]]
   * and is discarded: it never runs an old handler, is never rebound to a newer
   * one, and does not close the valid connection.
   */
  private[spoonbill] def selectFromPublishedBrowserView[A](
    expected: Option[Long],
    input: Connection.Input = Connection.Input.Callback
  )(select: => A): F[A] =
    selectPublishedRevision(expected, input, ObsoleteRevision.Discard)(select)

  private def selectPublishedRevision[A](expected: Option[Long], input: Connection.Input, obsolete: ObsoleteRevision)(
    select: => A
  ): F[A] =
    Effect[F].delay {
      renderPublication.synchronized {
        // An event that names no revision could run a handler of any display.
        // A view that resumes refuses it.
        if (Connection.unrevised(resumes, browserInput = obsolete == ObsoleteRevision.Discard, expected))
          throw UnrevisedBrowserEvent
        expected.foreach { value =>
          if (obsolete == ObsoleteRevision.BoundsOnly) {
            if (!Connection.inBounds(connection, value)) throw new SessionAccessDenied
          } else
            Connection.revision(connection, value, input) match {
              case Connection.Revision.Current => ()
              case Connection.Revision.Obsolete if obsolete == ObsoleteRevision.Discard => throw ObsoleteBrowserEvent
              case Connection.Revision.Obsolete | Connection.Revision.Denied => throw new SessionAccessDenied
            }
        }
        select
      }
    }.recoverF {
      case ObsoleteBrowserEvent =>
        Effect[F].delay {
          Metrics.ObsoleteBrowserEvents.update(_ + 1)
          // Metadata only: browser actions can carry credentials.
          reporter.debug("Obsolete browser event discarded")
        }.flatMap(_ => Effect[F].fail(ObsoleteBrowserEvent))
      case UnrevisedBrowserEvent =>
        // It runs nothing, as an obsolete event, and the view goes on.
        Effect[F].delay(reporter.warning("A browser event without a view revision was refused"))
          .flatMap(_ => Effect[F].fail(ObsoleteBrowserEvent))
      case error => close().flatMap(_ => Effect[F].fail(error))
    }

  private def checkRenderRevision(
    expected: Option[Long],
    input: Connection.Input,
    obsolete: ObsoleteRevision
  ): F[Unit] = selectPublishedRevision(expected, input, obsolete)(())

  private def requireOpen(): F[Unit] = Effect[F].delay {
    if (Connection.closed(connection)) throw new SessionAccessDenied
  }

  // An unguarded page may still have an owner check. This must not grant
  // access to any of the guarded frontend operations.
  private[spoonbill] def authorizeInteraction(): F[Unit] = authorizeWith(authorize.orElse(beforeUserCallback))

  // An owned unguarded view uses the same claim for input, callbacks and
  // output. Its shutdown notification may still be waiting for delivery.
  private[internal] def lostOwner(error: Throwable): Boolean = outputAdmission.exists(_.lostOwner(error))

  /** Whether the view starts application work: false once closed, replaced or retired. */
  private[spoonbill] def interactionIsLive: Boolean = Connection.admitsWork(connection)

  /**
   * An unguarded view whose route failed takes no more work: callbacks,
   * timers and history events are refused from now on. Its output stays
   * open, so the reload frame that follows still reaches its page.
   */
  private[spoonbill] def retire(): Unit = { advanceConnection(Connection.retire); () }

  // A render either accepts its patch before retirement or observes the
  // fence before offering it. Leave delivery of the control frame outside
  // this monitor, just as for close and its cleanup.
  private[internal] def retireAfterStorageFailure(retireApplication: () => Boolean): Boolean =
    renderPublication.synchronized {
      val won = retireApplication()
      if (won) advanceConnection(Connection.storageFailed(_, guarded, resumes))
      won
    }

  // A denied request still needs its original error for owner recognition.
  // Report a separate teardown failure without replacing that denial.
  private def denyOrClose[A](error: Throwable): F[A] = {
    val book = Effect.bookkeeping(Effect[F])
    val fence = book.recover(book.delayAsync(close(preserveReload = true))) {
      case NonFatal(other) =>
        if (other ne error)
          try reporter.error("Frontend cleanup after denial failed", other)
          catch { case NonFatal(_) => () }
    }
    book.flatMap(fence)(_ => book.fail(error))
  }

  /**
   * Admits a delay (`ctx.delay`) that fires, after authorization. An unguarded
   * view that is closed or retired starts none, as it starts no timer or
   * callback; its output stays open for the reload frame. A guarded view
   * checks its authority as before (the third review of 2026-11-24).
   */
  private[spoonbill] def admitDelay(): F[Unit] =
    authorizeInteraction().flatMap { _ =>
      if (guarded || interactionIsLive) Effect[F].unit else Effect[F].fail(new SessionAccessDenied)
    }.recoverF {
      case error if lostOwner(error) => Effect[F].fail(new SessionAccessDenied)
    }

  private[spoonbill] def selectLiveInteraction[A](select: => A): Option[A] = renderPublication.synchronized {
    if (interactionIsLive) Some(select) else None
  }

  private[spoonbill] def acceptInitialRender(accepted: () => Unit): F[Unit] = Effect[F].delay {
    renderPublication.synchronized {
      if (!interactionIsLive) throw new SessionAccessDenied
      // The page shows the server render: for a view that resumes it is
      // revision 0, published with the handlers that `accepted` stores.
      if (resumes) {
        if (!Connection.canPublish(connection, reset = true)) throw new SessionAccessDenied
        advanceConnection(Connection.published(_, reset = true))
      }
      accepted()
    }
  }

  /**
   * The interaction check with a selected authority observation. A complete
   * output producer replaces the separate current-authority check because its
   * single observation covers the current presentation as well.
   */
  private def authorizeWith(check: Option[() => F[Unit]]): F[Unit] =
    requireOpen().flatMap { _ =>
      if (Connection.replacing(connection) || Connection.reloading(connection)) Effect[F].fail(new SessionAccessDenied)
      else check.fold(Effect[F].unit)(run => Effect[F].delayAsync(run()))
    }.flatMap(_ => requireOpen()).recoverF {
      case error if Connection.replacing(connection) => Effect[F].fail(error)
      case error => denyOrClose(error)
    }

  private[spoonbill] def newAuthenticatedActionBinding(
    expectedDeparture: Option[Long] = None
  ): F[spoonbill.action.InvocationBinding] =
    if (authorize.isEmpty) Effect[F].fail(new SessionAccessDenied)
    else
      newActionBinding(expectedDeparture).flatMap { binding =>
        // Bind before awaiting authorization; it must never adopt a newer browser
        // generation merely because this check completed after departure.
        authorizeInteraction().as(binding)
      }

  private[spoonbill] def completeAuthentication(completionId: UUID): F[Unit] =
    if (authorize.isEmpty) Effect[F].fail(new SessionAccessDenied)
    else
      sensitiveRuntime
        .clearAll(spoonbill.core.sensitive.ClearReason.Navigation)
        .flatMap(_ => send(Procedure.CompleteAuthentication.code, completionId.toString))

  private[spoonbill] def recoverReplacement(id: spoonbill.core.auth.CeremonyId): F[Unit] =
    if (!guarded || replacementCompletion.isEmpty) Effect[F].fail(new SessionAccessDenied)
    else
      sensitiveRuntime
        .clearAll(spoonbill.core.sensitive.ClearReason.Navigation)
        .flatMap(_ => send(Procedure.RecoverAuthentication.code, id.value.toString))

  private[spoonbill] def completeReplacement(
    handoff: spoonbill.auth.CommittedReplacement,
    binding: spoonbill.action.InvocationBinding
  ): F[Unit] =
    requireOpen().flatMap { _ =>
      Effect[F].delay {
        if (
          !guarded || replacementCompletion.isEmpty || binding.connectionId != actionConnectionId ||
          !(handoff.invocationKey eq binding.replacementIdentity) ||
          !renderPublication.synchronized {
            reserveConnection(Connection.replace)
          }
        )
          throw new SessionAccessDenied
        sensitiveOutcomes.close()
      }
    }.flatMap(_ => sensitiveRuntime.clearAll(spoonbill.core.sensitive.ClearReason.Navigation))
      .flatMap(_ => outgoingQueue.enqueue(ReplacementOutgoing(handoff, binding)))

  /**
   * An uncertain/suppressed replacement observer cannot send a completion.
   * Retire only its own transport so bounded HTTP recovery can discover the
   * original outcome. The marker grants no authority and never replays work.
   */
  private[spoonbill] def retireReplacement(binding: spoonbill.action.InvocationBinding): F[Unit] =
    Effect[F].delayAsync {
      if (!binding.replacementAttempted.get()) Effect[F].unit
      else if (binding.connectionId != actionConnectionId) Effect[F].fail(new SessionAccessDenied)
      else close()
    }

  private[spoonbill] def presentSensitive(
    region: spoonbill.core.sensitive.RegionId,
    purpose: spoonbill.core.sensitive.Purpose,
    payload: spoonbill.sensitive.SensitivePayload,
    lifetime: FiniteDuration
  ): F[spoonbill.core.sensitive.DisclosureOutcome] =
    captureSensitiveAuthorization.filter(_ => guarded) match {
      case None => Effect[F].fail(new SessionAccessDenied)
      case Some(capture) =>
        authorizeInteraction().flatMap(_ => Effect[F].delayAsync(capture(purpose))).flatMap { permit =>
          sensitiveRuntime.present(region, purpose, payload, lifetime, permit) { id =>
            Effect[F].delay {
              // The ordinary output guard runs here; the dedicated runtime performs
              // the sensitive producer/audience check once at the actual handoff.
              if (
                Connection.closed(connection) || !outgoingQueue
                  .offerUnsafe(SensitiveOutgoing(id, Some(() => Effect[F].unit), () => sensitiveRuntime.pending(id)))
              ) throw new SessionAccessDenied
            }
          }
        }
    }

  private[spoonbill] def clearSensitive(region: spoonbill.core.sensitive.RegionId): F[Unit] =
    sensitiveRuntime.clearRegion(region)

  /**
   * Clear any remaining disclosure before reopening input. A generic DOM
   * patch cannot reopen a client navigation fence.
   */
  private[spoonbill] def completeSensitiveNavigation(counter: Long): F[Unit] =
    sensitiveRuntime
      .clearAll(spoonbill.core.sensitive.ClearReason.Navigation)
      .flatMap(_ => sendRaw(s"[24,$counter]", protectedOutput = false, rejectIfFull = true))
      .recoverF { case error => close().flatMap(_ => Effect[F].fail(error)) }

  /**
   * Confirms navigation `counter` to its page (procedure 24). Called once the
   * route of that history event has been rendered and published, so the
   * page has applied the route's patch when it reads this. The page drops
   * its user events from the history event until then, and with them every
   * click on the display that the user left.
   */
  private[spoonbill] def confirmNavigation(counter: Long): F[Unit] =
    if (guarded) completeSensitiveNavigation(counter)
    else send(Procedure.SensitiveNavigationComplete.code, counter)

  /**
   * The URL of the render that publishes the route of navigation `counter` of
   * an unguarded view, in place of its plain URL frame. A page that waits for
   * that navigation gives this URL to the entry of its tab that the user
   * chose, and skips any other URL while it waits. An older client takes it
   * as a plain change of the URL and ignores the number; since it is the
   * render's only URL frame, such a client changes its URL once, as before
   * (the reviews of 2026-11-24).
   */
  private[spoonbill] def changeNavigationUrl(pq: PathAndQuery, counter: Long): F[Unit] =
    send(Procedure.ChangePageUrl.code, pq.mkString, counter)

  // Thousands of unused downloads can all cancel synchronously. Reuse
  // the stream interpreter's stack-safe loop and keep the first failure.
  private def cleanup(steps: List[() => F[Unit]]): F[Unit] = {
    val book = Effect.bookkeeping(Effect[F])
    val attempted = book.flatMap(Stream.emits(steps).mat[F]()(using book)) { stream =>
      stream.foldAsync(Option.empty[Throwable]) { (first, step) =>
        book.recover(book.map(book.delayAsync(step()))(_ => first)) {
          case NonFatal(error) => first.orElse(Some(error))
        }
      }
    }
    book.flatMap(attempted)(_.fold(book.unit)(book.fail[Unit]))
  }

  private[spoonbill] def close(): F[Unit] = close(preserveReload = false)

  private def close(preserveReload: Boolean): F[Unit] = Effect[F].uncancelable {
    Effect[F].delayAsync {
      // Order a late denial against the storage-failure fence. Only an
      // explicit close may discard a reload that has already won.
      val fenced = renderPublication.synchronized {
        if (preserveReload && Connection.reloading(connection)) false
        else { advanceConnection(Connection.close); true }
      }
      // Claim before callbacks: a callback or input cancellation may close this
      // frontend recursively, and must not wait for its own cleanup to finish.
      @tailrec def claim(): List[FrontendCloseMachine.Command] = {
        val before = cleanupState.get()
        val (next, commands) = FrontendCloseMachine.close(before)
        if (next == before || cleanupState.compareAndSet(before, next)) commands else claim()
      }
      if (!fenced) Effect[F].unit
      else cleanup(claim().map { command => () => {
        import FrontendCloseMachine.Command.*
        command match {
          case FailActions => Effect[F].delay(pendingUserActions.close())
            .flatMap(waiting => cleanup(waiting.map(callback => () => Effect[F].delay(callback()))))
          case CancelDownloads => downloadBook.flatMap(downloadBook.delay(downloadFiles.close())) { entries =>
            cleanup(entries.map(entry => () => entry.stop()))
          }
          case CloseStrings => stringRequests.close()
          case CloseForms => formRequests.close()
          case CloseFiles => fileRequests.close()
          case CloseFileNames => fileNameRequests.close()
          case CloseSensitiveOutcomes => Effect[F].delay(sensitiveOutcomes.close())
          case CloseSensitiveRuntime => sensitiveRuntime.close()
          case CancelOutput => outgoingQueue.stream.cancel()
          case CancelActions => userActions.stream.cancel()
          case CloseRacks => cleanup(guardedRacks.toList.flatten.map(queue => () => queue.close()))
          case CancelInput => incomingMessages.cancel()
        }
      }})
    }
  }

  /**
   * One admission/execution queue for DOM, history and user callbacks. Browser
   * replies and liveness are processed outside it so a handler can await RPC.
   */
  private[spoonbill] def runUserAction[A](operation: => F[A], expectedRevision: Option[Long] = None): F[A] =
    enqueueUserAction(operation, expectedRevision, Connection.Input.History, () => None)

  /**
   * A queued browser action from before departure is discarded before selecting
   * its revision or constructing a domain effect. Already running actions
   * finish before the serialized recovery barrier; browser RPC replies remain
   * live. An action made obsolete by a newer render is discarded as well, after
   * it has observed current authority.
   */
  private[spoonbill] def runBrowserAction(
    operation: => F[Unit],
    expectedRevision: Option[Long],
    departure: Long,
    input: Connection.Input = Connection.Input.Callback
  ): F[Unit] =
    enqueueUserAction(
      operation,
      expectedRevision,
      input,
      () => Option.when(departure != connection.departure)(()),
      obsoleteResult = Some(())
    )

  /**
   * `obsoleteResult` is the outcome of a discarded obsolete browser event. Without
   * it, an older revision is denied and closes the connection, as history and
   * programmatic transitions require.
   */
  private def enqueueUserAction[A](
    operation: => F[A],
    expectedRevision: Option[Long],
    input: Connection.Input,
    staleResult: () => Option[A],
    obsoleteResult: Option[A] = None
  ): F[A] =
    if (!guarded) {
      // Check the owner before selecting the revision. A newer render or
      // retirement may win while that effect is suspended.
      val admitted = beforeUserCallback match {
        case None        => Effect[F].delay(interactionIsLive)
        case Some(check) =>
          Effect[F].delayAsync(check())
            .recoverF { case error => denyOrClose[Unit](error) }
            .flatMap(_ => Effect[F].delay(interactionIsLive))
      }
      admitted.flatMap {
        // A closed or retired view drops a browser callback and denies a user action.
        case false => obsoleteResult.fold(Effect[F].fail[A](new SessionAccessDenied))(Effect[F].pure(_))
        case true =>
          obsoleteResult match {
            // Check the published revision right before the callback runs.
            case Some(discarded) if Connection.checkedBeforeRun(resumes, browserInput = true) =>
              checkRenderRevision(expectedRevision, input, ObsoleteRevision.Discard)
                .flatMap(_ => Effect[F].delayAsync(operation))
                .recover { case ObsoleteBrowserEvent => discarded }
            case _ => Effect[F].delayAsync(operation)
          }
      }
    }
    else
      Effect[F].promise[A] { callback =>
        // A local key, not an identifier; avoids the shared SecureRandom per action.
        val id        = userActionKeys.incrementAndGet()
        val completed = new AtomicBoolean(false)
        def finish(result: Either[Throwable, A]): Unit =
          if (completed.compareAndSet(false, true)) {
            pendingUserActions.remove(id)
            callback(result)
          }
        val registered = pendingUserActions.put(id, () => finish(Left(new SessionAccessDenied)))
        val job = () =>
          Effect[F]
            .delay(staleResult())
            .flatMap {
              case Some(result) => Effect[F].pure(result)
              case None =>
                beforeUserCallback
                  .fold(Effect[F].unit)(ready => Effect[F].delayAsync(ready()))
                  // Obsolete browser input must still observe revoked authority
                  // before it is discarded. Future/invalid revisions close now.
                  .flatMap(_ =>
                    checkRenderRevision(
                      expectedRevision,
                      input,
                      if (obsoleteResult.nonEmpty) ObsoleteRevision.BoundsOnly else ObsoleteRevision.Deny
                    )
                  )
                  .flatMap(_ => authorizeInteraction())
                  .flatMap(_ =>
                    checkRenderRevision(
                      expectedRevision,
                      input,
                      if (obsoleteResult.nonEmpty) ObsoleteRevision.Discard else ObsoleteRevision.Deny
                    )
                  )
                  .flatMap(_ =>
                    Effect[F].delayAsync {
                      // Readiness/authorization may have yielded to departure. This last
                      // check shares its thunk with construction of the application effect.
                      staleResult() match {
                        case Some(result) => Effect[F].pure(result)
                        case None         => operation
                      }
                    }
                  )
            }
            .map(result => finish(Right(result)))
            .recover {
              case ObsoleteBrowserEvent =>
                obsoleteResult match {
                  case Some(value) => finish(Right(value))
                  case None        => finish(Left(ObsoleteBrowserEvent))
                }
              case error => finish(Left(error))
            }
        if (!registered || Connection.closed(connection) || !userActions.offerUnsafe(job)) {
          close().runAsyncForget
          finish(Left(new SessionAccessDenied))
        }
      }

  private[spoonbill] def browserAdmission(departure: Long): spoonbill.action.InvocationAdmission =
    new spoonbill.action.InvocationAdmission(() =>
      Connection.live(connection) && (!guarded || departure == connection.departure)
    )

  private[spoonbill] def newActionBinding(
    expectedDeparture: Option[Long] = None
  ): F[spoonbill.action.InvocationBinding] =
    Effect[F].delay(
      new spoonbill.action.InvocationBinding(
        spoonbill.core.security.Identifiers.InvocationId.fromUuid(java.util.UUID.randomUUID()),
        actionConnectionId,
        Option.when(guarded && captureSensitiveAuthorization.nonEmpty)(sensitiveOutcomes),
        browserAdmission(expectedDeparture.getOrElse(connection.departure)),
        expectedActionAuthority
      )
    )

  private val lastDescriptor            = new AtomicLong(0)
  private val avgDiffTime               = new AtomicLong(0)
  private val remoteDomChangesPerformer = new RemoteDomChangesPerformer()
  private val scheduler                 = Scheduler[F]

  private val customCallbacks = mutable.Map.empty[String, String => F[Unit]]
  private val downloadFiles   = new FrontendPendingRegistry[String, Download]
  private val downloadBook    = Effect.bookkeeping(Effect[F])
  private val rpcDeadlines = rpcDeadlineScheduler.getOrElse(new RpcDeadlineScheduler {
    def schedule(delay: FiniteDuration)(expire: () => Unit): () => Unit = {
      val callback      = new java.util.concurrent.atomic.AtomicReference(Option(expire))
      val runtimeEffect = Effect[F]
      val task          = scheduler.unsafeScheduleOnce(delay)(runtimeEffect.delay(callback.getAndSet(None).foreach(_.apply())))
      // A canceled TimerTask may stay in the scheduler queue until its due time;
      // do not let that retain the request callback or the owning connection.
      () => { callback.set(None); task.unsafeCancel() }
    }
  })
  private val stringRequests =
    new OwnedBrowserRequests[F, String](rpcDeadlines, rpcSettings.maxPendingPerKind, () => new SessionAccessDenied)
  private lazy val sensitiveOutcomes = new SensitiveDisclosureScope(rpcDeadlines)
  private val formRequests =
    new OwnedBrowserRequests[F, FormData](rpcDeadlines, rpcSettings.maxPendingPerKind, () => new SessionAccessDenied)
  private val fileRequests = new OwnedBrowserRequests[F, Stream[F, Bytes]](
    rpcDeadlines,
    rpcSettings.maxPendingPerKind,
    () => new SessionAccessDenied
  )
  private val fileNameRequests = new OwnedBrowserRequests[F, List[(String, Long)]](
    rpcDeadlines,
    rpcSettings.maxPendingPerKind,
    () => new SessionAccessDenied
  )

  private sealed trait Outgoing {
    final override def toString: String = "Outgoing(<redacted>)"
  }
  private sealed trait AuthorizedOutgoing extends Outgoing {
    def producer: Option[() => F[Unit]]
    def pending: () => Boolean
  }
  private case class MessageOutgoing(
    message: String,
    producer: Option[() => F[Unit]],
    pending: () => Boolean,
    kind: FrameKind
  ) extends AuthorizedOutgoing
  private case class SensitiveOutgoing(
    id: spoonbill.core.sensitive.PresentationId,
    producer: Option[() => F[Unit]],
    pending: () => Boolean
  ) extends AuthorizedOutgoing
  private case class ReplacementOutgoing(
    handoff: spoonbill.auth.CommittedReplacement,
    binding: spoonbill.action.InvocationBinding
  ) extends Outgoing
  private val outgoingQueue = if (authorize.nonEmpty) Queue[F, Outgoing](256) else Queue[F, Outgoing]()
  private lazy val sensitiveRuntime = new SensitiveRuntime[F](
    actionConnectionId,
    rpcDeadlines,
    (id, region) =>
      sendRaw(
        s"""[23,"$actionConnectionId","${id.value}","${region.value}"]""",
        protectedOutput = false,
        rejectIfFull = true
      ).recoverF { case _ => close() }
  )
  private val pendingUserActions = new FrontendPendingRegistry[Long, () => Unit]
  private val userActionKeys     = new AtomicLong(0L)
  private val userActions        = Queue[F, () => F[Unit]](128)
  if (guarded) userActions.stream.foreach(job => job()).runAsyncForget

  private case class Incoming(code: Int, args: String, revision: Option[Long] = None, departure: Long = 0L) {
    override def toString: String = s"Incoming($code,<redacted>)"
  }
  private val guardedRacks = Option.when(guarded)(Vector.fill(3)(Queue[F, Incoming](128)))
  private def rack(message: Incoming): Int = message match {
    case Incoming(CallbackType.DomEvent.code, _, _, _) => 0
    case Incoming(CallbackType.History.code, _, _, _)  => 1
    case _                                             => 2
  }
  private def closeOnRoutingOverflow(source: Stream[F, Incoming]): Stream[F, Incoming] = new Stream[F, Incoming] {
    def pull(): F[Option[Incoming]] = source.pull().recoverF {
      case error: StreamSortOverflowException =>
        // The legacy input is a Hub lane: canceling that lane alone leaves the
        // activity watcher and raw connection alive. Output EOF drives the
        // transport release and the session's raw-input retirement signal.
        close().recover { case NonFatal(_) => () }.flatMap(_ => Effect[F].fail(error))
      // A message that the view cannot read fails every lane. A view that
      // resumes closes then, for the same reason.
      case error if Connection.closesOnFailedInput(guarded, resumes) =>
        close().recover { case NonFatal(_) => () }.flatMap(_ => Effect[F].fail(error))
    }
    def cancel(): F[Unit] = source.cancel()
  }
  private val List(rawDomEvents, rawBrowserHistoryChanges, rawClientMessages) = guardedRacks match {
    case Some(queues) => queues.map(_.stream).toList
    case None         => incomingMessages.map(parseMessage).sort(3)(rack).map(closeOnRoutingOverflow)
  }

  /**
   * The output of this view. `wrap` makes the element of a frame from its
   * message, its kind, and whether the view still waits for the answer to it.
   * A command that expired while it was queued is not handed out. A view has
   * one consumer of its output: [[outgoingFrames]] or [[outgoingMessages]].
   */
  private def output[A](wrap: (String, FrameKind, () => Boolean) => A): Stream[F, A] = outgoingQueue.stream.mapAsync {
    case ReplacementOutgoing(handoff, binding) =>
      requireOpen()
        .flatMap(_ =>
          replacementCompletion.fold(Effect[F].fail[spoonbill.auth.BrowserReplacementControl](new SessionAccessDenied))(
            admit => Effect[F].delayAsync(admit(handoff, binding))
          )
        )
        .map[Option[A]](control =>
          Some(wrap(s"[${Procedure.CompleteAuthentication.code},\"${control.completionId}\"]", FrameKind.Other, alwaysAwaited))
        )
        .recoverF { case error => close().flatMap(_ => Effect[F].fail(error)) }
    case outgoing: AuthorizedOutgoing =>
      // Protected frames can already be waiting ahead of the reload, or
      // in an asynchronous owner check when storage fails.
      def revoked = outgoing.producer.nonEmpty && Connection.reloading(connection)
      if (Connection.replacing(connection) || revoked || !outgoing.pending()) Effect[F].pure(Option.empty[A])
      else {
      val fused =
        if (outputAdmission.isEmpty) None
        else outgoing.producer.collect { case value: FusedOutputAuthorization[F] @unchecked => value }
      val allowed = outgoing.producer match {
        case Some(_: FusedOutputAuthorization[F] @unchecked) if fused.nonEmpty => requireOpen()
        // The release barrier: one fresh observation for current and produced
        // presentation, immediately before transport handoff.
        case Some(check: CompleteOutputAuthorization[F] @unchecked) => authorizeWith(Some(check))
        case Some(check) =>
          authorizeInteraction().flatMap(_ => Effect[F].delayAsync(check())).flatMap(_ => requireOpen())
        case None => requireOpen()
      }
      val materialized = allowed.flatMap { _ =>
        outgoing match {
          case SensitiveOutgoing(id, _, _) => sensitiveRuntime.pull(id)
          case MessageOutgoing(message, _, _, _) => Effect[F].pure(Option.when(outgoing.pending())(message))
        }
      }
      val admitted = fused.orElse(outputAdmission) match {
        case Some(admit) if outgoing.producer.nonEmpty =>
          materialized.flatMap {
            case Some(message) => admit(message).map(Some(_))
            case None          => Effect[F].pure(Option.empty[String])
          }
        // Preserve the existing effect chain for single-owner applications.
        case _ => materialized
      }
      admitted
        .map(_.filterNot(_ => revoked).map { message =>
          outgoing match {
            case value: MessageOutgoing => wrap(message, value.kind, value.pending)
            case _                      => wrap(message, FrameKind.Other, alwaysAwaited)
          }
        })
        .recoverF {
          case _ if revoked => Effect[F].pure(Option.empty[A])
          case error => close().flatMap(_ => Effect[F].fail(error))
        }
    }
  }.collect { case Some(frame) => frame }

  /**
   * The output of this view for a long-polling entry: each frame with its
   * kind, and for a command whether the view still waits for its answer.
   */
  val outgoingFrames: Stream[F, Frontend.OutgoingFrame] = output(Frontend.OutgoingFrame(_, _, _))

  /** The output of this view as plain messages, for a WebSocket. */
  val outgoingMessages: Stream[F, String] = output((message, _, _) => message)

  val domEventMessages: Stream[F, Frontend.DomEventMessage] =
    rawDomEvents.mapAsync { case Incoming(_, args, revision, departure) =>
      Effect[F]
        .delay(Frontend.decodeDomEvent(args).copy(renderRevision = revision, sensitiveDeparture = departure))
        .recoverF { case error =>
          if (Connection.closesOnFailedInput(guarded, resumes)) close().flatMap(_ => Effect[F].fail(error))
          else Effect[F].fail(error)
        }
    }

  val browserHistoryMessages: Stream[F, BrowserHistoryMessage] =
    rawBrowserHistoryChanges.mapAsync { case Incoming(_, args, revision, _) =>
      Effect[F].delay {
        // Every view numbers its history events, in the order in which they
        // arrive. Both confirm after publication. A guarded view must also
        // clear sensitive presentations before confirming.
        val counter = advanceConnection(Connection.navigate).navigation
        if (counter > 9007199254740991L) throw new SessionAccessDenied
        BrowserHistoryMessage(
          PathAndQuery.fromString(args),
          revision,
          sensitiveNavigation = Option.when(guarded)(counter),
          confirmedNavigation = Option.when(!guarded)(counter)
        )
      }.flatMap { message =>
        // Retire before joining the user queue: an earlier disclosure may be
        // waiting for its acknowledgement and must be released first.
        sensitiveRuntime.clearAll(spoonbill.core.sensitive.ClearReason.Navigation).as(message)
      }.recoverF { case _ =>
        val error = new IllegalArgumentException("Invalid browser history message")
        if (Connection.closesOnFailedInput(guarded, resumes)) close().flatMap(_ => Effect[F].fail(error))
        else Effect[F].fail(error)
      }
    }

  private def enqueueOutput(
    str: String,
    kind: OutputKind,
    producer: Option[() => F[Unit]],
    pending: () => Boolean,
    rejectIfFull: Boolean,
    resetView: Boolean,
    onPublished: () => Unit
  ): F[Unit] =
    if (recoversView && kind.changesPage)
      Effect[F].delay {
        // Reserve the revision and publish in one critical section *after* the
        // asynchronous authorization checks. Concurrent producers cannot reorder
        // sequence numbers or publish a direct property mutation without a stamp.
        renderPublication.synchronized {
          if (!interactionIsLive) throw new SessionAccessDenied
          import spoonbill.core.security.Versions.ViewOwnershipEpoch.*
          if (!Connection.canPublish(connection, resetView)) throw new SessionAccessDenied
          val frame = if (resetView) {
            val epoch = viewRecoveryEpoch.getOrElse(throw new SessionAccessDenied)
            s"""[19,"${epoch.toLong}","$actionConnectionId","0",$str]"""
          } else {
            val previous = connection.view match {
              case Connection.View.Published(value, _, _) => value
              case _ => throw new SessionAccessDenied
            }
            s"""[20,"$actionConnectionId","$previous","${previous + 1L}",$str]"""
          }
          if (!outgoingQueue.offerUnsafe(MessageOutgoing(frame, producer, pending, FrameKind.Dom))) throw new SessionAccessDenied
          // offerUnsafe may resume a consumer inline, including a recursive
          // close. Publish only the view onto the latest connection state.
          advanceConnection(published(kind, resetView))
          onPublished()
          ()
        }
      }
    else if (rejectIfFull)
      Effect[F].delay {
        if (!outgoingQueue.offerUnsafe(MessageOutgoing(str, producer, pending, frameKind(kind, rejectIfFull))))
          throw ClientSideException("Browser output queue is full")
      }
    else {
      // A DOM frame of a view that resumes is one more revision. It is
      // counted and its handlers are stored in the step that offers it.
      val counted = resumes && kind.changesPage
      def offer(): F[Unit] = Effect[F].delay {
        renderPublication.synchronized {
          if (
            Connection.closed(connection) ||
            (producer.nonEmpty && Connection.reloading(connection)) ||
            (kind.changesPage && Connection.replacing(connection)) ||
            (counted && !Connection.canPublish(connection, reset = false))
          )
            throw new SessionAccessDenied
          if (!pending()) true
          else if (outgoingQueue.offerUnsafe(MessageOutgoing(str, producer, pending, frameKind(kind, rejectIfFull)))) {
            if (counted) advanceConnection(published(kind, reset = false))
            onPublished()
            true
          }
          else if (outgoingQueue.isClosed) throw new SessionAccessDenied
          else false
        }
      }.flatMap {
        case true  => Effect[F].unit
        case false => outgoingQueue.canOffer.flatMap(_ => offer())
      }
      offer()
    }

  /** A render and a direct property set both change the page. Only a render brings new handlers. */
  private enum OutputKind {
    case Render, Other
    case PropertySet(id: Id)
    def changesPage: Boolean = this != Other
  }

  private def published(kind: OutputKind, reset: Boolean): Connection.State => Connection.State = kind match {
    case OutputKind.PropertySet(id) => Connection.propertySet(_, id)
    case _                          => Connection.published(_, reset)
  }

  private val alwaysAwaited: () => Boolean = () => true

  /** A request that waits for an answer is a command; it is rejected, not held, when the queue is full. */
  private def frameKind(kind: OutputKind, rejectIfFull: Boolean): FrameKind =
    if (kind.changesPage) FrameKind.Dom
    else if (rejectIfFull) FrameKind.Command
    else FrameKind.Other

  private def sendRaw(
    str: String,
    kind: OutputKind = OutputKind.Other,
    protectedOutput: Boolean = true,
    producer: Option[() => F[Unit]] = None,
    pending: () => Boolean = () => true,
    rejectIfFull: Boolean = false,
    resetView: Boolean = false,
    onPublished: () => Unit = () => ()
  ): F[Unit] =
    if (!pending()) Effect[F].unit
    else if (!protectedOutput)
      requireOpen().flatMap(_ => enqueueOutput(str, kind, None, pending, rejectIfFull, resetView, onPublished))
    else {
      val captured = producer match {
        case Some(check) => Effect[F].pure(check)
        case None =>
          captureOutputAuthorization.fold(Effect[F].pure(() => authorizeInteraction()))(capture =>
            Effect[F].delayAsync(capture())
          )
      }
      captured.flatMap { check =>
        val allowed = check match {
          // Current and produced presentation are checked together when this
          // fixed frame is admitted, before any transport receives it.
          case _: FusedOutputAuthorization[F] @unchecked if outputAdmission.nonEmpty => requireOpen()
          // Likewise checked once at release. A rendered frame's presentation
          // was already authorized by the guarded snapshot it was rendered from.
          case _: CompleteOutputAuthorization[F] @unchecked => requireOpen()
          case _                                            => authorizeInteraction().flatMap(_ => Effect[F].delayAsync(check()))
        }
        allowed.flatMap { _ =>
          if (!pending()) Effect[F].unit
          else enqueueOutput(str, kind, Some(check), pending, rejectIfFull, resetView, onPublished)
        }
      }.recoverF { case error => denyOrClose[Unit](error) }
    }

  private def send(args: Any*): F[Unit] = sendWithProducer(None, () => true, false, OutputKind.Other, args: _*)

  private def sendRequest(pending: () => Boolean, args: Any*): F[Unit] =
    sendWithProducer(None, pending, true, OutputKind.Other, args: _*)

  private def sendWithProducer(
    producer: Option[() => F[Unit]],
    pending: () => Boolean,
    rpc: Boolean,
    kind: OutputKind,
    args: Any*
  ): F[Unit] = {

    val sb = new mutable.StringBuilder()
    sb.append('[')
    args.foreach {
      case s: String =>
        sb.append('"')
        jsonEscape(sb, s, unicode = true)
        sb.append('"')
        sb.append(',')
      case x =>
        sb.append(x.toString)
        sb.append(',')
    }
    sb.update(sb.length - 1, ' ') // replace last comma to space
    sb.append(']')
    val control = args.headOption.exists {
      case code: Int => ControlProcedureCodes.contains(code)
      case _         => false
    }
    sendRaw(sb.result(), kind, protectedOutput = !control, producer = producer, pending = pending, rejectIfFull = rpc)
  }

  def listenEvent(name: String, preventDefault: Boolean): F[Unit] =
    send(Procedure.ListenEvent.code, name, preventDefault)

  // Consult the same policy as the HTTP router before registering a
  // descriptor, scheduling a browser timeout or taking a download source.
  private def transferDescriptor(): F[String] = bridge match {
    case SessionMode.Bridge.HttpAndWebSocket => nextDescriptor()
    case SessionMode.Bridge.WebSocketOnly    => Effect[F].fail(new FileBridgeUnavailable)
  }

  def uploadForm(id: Id): F[FormData] =
    for {
      descriptor <- transferDescriptor()
      result <-
        formRequests.request(descriptor, rpcSettings.fileTimeout, () => ClientSideException("UploadForm timed out"))(
          pending => sendRequest(pending, Procedure.UploadForm.code, id.mkString, descriptor)
        )
    } yield result

  def listFiles(id: Id): F[List[(String, Long)]] =
    for {
      descriptor <- transferDescriptor()
      files <- fileNameRequests.request(
                 descriptor,
                 rpcSettings.requestTimeout,
                 () => ClientSideException("ListFiles timed out")
               )(pending => sendRequest(pending, Procedure.ListFiles.code, id.mkString, descriptor))
    } yield files

  def uploadFile(id: Id, handler: FileHandler): F[Stream[F, Bytes]] =
    for {
      descriptor <- transferDescriptor()
      file <-
        fileRequests.request(descriptor, rpcSettings.fileTimeout, () => ClientSideException("UploadFile timed out"))(
          pending => sendRequest(pending, Procedure.UploadFile.code, id.mkString, descriptor, handler.fileName)
        )
    } yield file

  def downloadFile(name: String, stream: Stream[F, Bytes], size: Option[Long], mimeType: String): F[Unit] =
    transferDescriptor().flatMap { id =>
      val entry = new Download(id, stream, size, mimeType)
      val announce = downloadBook.delayAsync {
        if (!downloadFiles.put(id, entry)) throw new SessionAccessDenied
        requireOpen().flatMap(_ => send(Procedure.DownloadFile.code, id, name))
      }
      entry.protect(announce)
    }

  /** One authorized GET takes the descriptor. The entry stays registered
    * through transmission so closing the page can still cancel its source.
    */
  def resolveFileDownload(descriptor: String): F[Option[DownloadFileMeta[F]]] =
    selectDownload(descriptor, head = false)

  private[spoonbill] def resolveFileDownload(
    descriptor: String, handoff: Option[DownloadHandoff[F]]
  ): F[Option[DownloadFileMeta[F]]] =
    selectDownload(descriptor, head = false, handoff)

  /** HEAD can inspect a serving file, but cannot pull or cancel its body. */
  private[spoonbill] def describeFileDownload(descriptor: String): F[Option[DownloadFileMeta[F]]] =
    selectDownload(descriptor, head = true)

  private def selectDownload(
    id: String, head: Boolean, handoff: Option[DownloadHandoff[F]] = None
  ): F[Option[DownloadFileMeta[F]]] = {
    // At request time only the original owner's refusal means Gone. A
    // failed check after the headers have left still aborts with its cause.
    val authorized = downloadBook.recoverF(authorizeInteraction()) {
      case error if lostOwner(error) => downloadBook.fail[Unit](new SessionAccessDenied)
    }
    downloadBook.flatMap(authorized) { _ =>
      downloadBook.delay {
        val selected = downloadFiles.select(id) { current =>
          if (!interactionIsLive) throw new SessionAccessDenied
          current.filter(entry => head || entry.claim(handoff))
        }
        selected.map(_.metadata(head))
      }
    }
  }

  /** The registry monitor orders claims, delivery and detachment. A
    * descriptor is unique for this frontend. Only an exhausted body can
    * replay EOF. Cancellation must abort even an unsized HTTP response.
    */
  private final class Download(id: String, initial: Stream[F, Bytes], size: Option[Long], mime: String)
      extends Stream[F, Bytes] {
    import scala.concurrent.{Future, Promise, blocking}
    import spoonbill.effect.StreamOperation
    import DownloadMachine.{Command, Event, State}
    import State.*

    private type Source = Stream[F, Bytes]
    private type Receipt = Future[Unit]
    private var phase: State[Source, Receipt] = Available(initial)

    def metadata(head: Boolean): DownloadFileMeta[F] =
      DownloadFileMeta(if (head) Stream.empty[F, Bytes] else this, size, mime)

    private def advance(event: Event[Receipt]): Command[Source, Receipt] = downloadFiles.synchronized {
      val (next, command) = DownloadMachine.step(phase, event)
      phase = next
      command match {
        case Command.Dispatch(_) | Command.Release(_) | Command.Retire => downloadFiles.remove(id)
        case _ => ()
      }
      command
    }

    def claim(handoff: Option[DownloadHandoff[F]]): Boolean = downloadFiles.synchronized {
      val (next, command) = DownloadMachine.step(phase, Event.Claim)
      // Publish the withdrawal right before spending the descriptor. An
      // already ended request cannot take it. Any racing stop must first
      // enter this same monitor, so it will see Serving.
      val accepted = command == Command.Claimed && handoff.forall(_.register(this, () => stop()))
      if (accepted) phase = next
      accepted
    }

    // Only the release owner reports its failure. Other writers need a
    // completion signal, even if cancellation ends in a native failure.
    // The finalizer runs inside the mask so it cannot overtake the release.
    private def release(source: Source, done: Promise[Unit]): F[Unit] =
      downloadBook.guarantee(downloadBook.delayAsync(StreamOperation.protect(source.cancel()))) {
        downloadBook.delay { done.trySuccess(()); () }
      }

    def cancel(): F[Unit] = {
      val claim = downloadBook.uncancelable {
        downloadBook.delayAsync[Option[Receipt]] {
          val done = Promise[Unit]()
          advance(Event.Cancel(done.future)) match {
            case Command.Release(source) => downloadBook.map(release(source, done))(_ => None)
            case Command.Join(receipt)   => downloadBook.pure(Some(receipt))
            case _                       => downloadBook.pure(None)
          }
        }
      }
      downloadBook.flatMap(claim) {
        case Some(receipt) =>
          downloadBook.promise(resume => receipt.foreach(_ => resume(Right(())))(ExecutionContext.parasitic))
        case None => downloadBook.unit
      }
    }

    // A finalizer can wait for the writer to observe failure and close the
    // transport. Dispatch even construction of an eager cancel off the page
    // and writer threads. Page close and failed pulls never join the receipt.
    def stop(primary: Option[Throwable] = None): F[Unit] = downloadBook.delay {
      val done = Promise[Unit]()
      advance(Event.Stop(done.future)) match {
        case Command.Dispatch(source) =>
          def settled(result: Either[Throwable, Unit]): Unit = {
            done.trySuccess(()) // Includes a rejected dispatch.
            result.left.foreach { error =>
              if (!primary.exists(_ eq error))
                try reporter.error("Download cleanup failed", error)
                catch { case NonFatal(_) => () }
            }
          }
          try {
            val cleanup = downloadBook.fork(blocking(downloadBook.uncancelable(release(source, done))))(
              ExecutionContext.global
            )
            downloadBook.runAsync(cleanup)(settled)
          } catch { case NonFatal(error) => settled(Left(error)) }
        case _ => ()
      }
    }

    def protect[A](task: F[A]): F[A] = downloadBook.recoverF(task) { case error =>
      downloadBook.flatMap(downloadBook.recover(stop(Some(error))) { case NonFatal(_) => () })(_ => downloadBook.fail(error))
    }

    private def admit(chunk: Bytes): F[Bytes] = outputAdmission match {
      case None => downloadBook.pure(chunk)
      case Some(check) =>
        // A canceled consumer cannot start a new check with a late chunk.
        // Freeze outside the monitor. Conversion errors belong to the
        // transfer and only an authority failure fences the page.
        downloadFiles.synchronized(requireServing())
        val frozen = Bytes.wrap(chunk.asArray.clone())
        downloadBook.flatMap(authorizeInteraction()) { _ =>
          // The writer can leave while the page check is pending. A
          // withdrawn claim is local to this download, outside recovery
          // for a refusal of the output itself.
          downloadFiles.synchronized(requireServing())
          downloadBook.recoverF(downloadBook.delayAsync(check(frozen))) {
            case error => denyOrClose[Bytes](error)
          }
        }
    }

    private def canceled(): Nothing = throw new DownloadCanceled

    private def requireServing(): Unit = phase match {
      case Serving(_) if interactionIsLive => ()
      case _ => canceled()
    }

    private def deliver(result: Option[Bytes]): Option[Bytes] = downloadFiles.synchronized {
      requireServing()
      if (result.isEmpty) advance(Event.Eof)
      result
    }

    def pull(): F[Option[Bytes]] = protect(downloadBook.delayAsync {
      downloadFiles.synchronized(phase) match {
        case Exhausted => downloadBook.none
        case Serving(source) if interactionIsLive =>
          downloadBook.flatMap(Effect[F].delayAsync(source.pull())) {
            case None        => downloadBook.delay(deliver(None))
            case Some(chunk) => downloadBook.map(admit(chunk))(value => deliver(Some(value)))
          }
        case _ => canceled()
      }
    })
  }

  def focus(id: Id): F[Unit] =
    send(Procedure.Focus.code, id.mkString)

  private def nextDescriptor(): F[String] = requireOpen().flatMap { _ =>
    Effect[F].delay {
      @tailrec def next(): String = {
        val descriptor = lastDescriptor.get()
        if (descriptor == Long.MaxValue) throw new IllegalStateException("Browser request descriptors exhausted")
        if (lastDescriptor.compareAndSet(descriptor, descriptor + 1L)) descriptor.toString else next()
      }
      next()
    }
  }

  def extractProperty(id: Id, name: String): F[String] =
    for {
      descriptor <- nextDescriptor()
      _ <- Effect[F].delay {
             reporter.debug(s"ExtractProperty request: id=${id.mkString} name=$name descriptor=$descriptor")
           }
      result <- stringRequests.request(
                  "property:" + descriptor,
                  rpcSettings.propertyTimeout,
                  () => ClientSideException("ExtractProperty timed out")
                )(pending => sendRequest(pending, Procedure.ExtractProperty.code, descriptor, id.mkString, name))
      _ <- Effect[F].delay {
             reporter.debug(s"ExtractProperty response: descriptor=$descriptor length=${result.length}")
           }
    } yield result

  def setProperty(id: Id, name: String, value: Any): F[Unit] =
    sendWithProducer(
      None,
      () => true,
      false,
      OutputKind.PropertySet(id),
      Procedure.ModifyDom.code,
      ModifyDomProcedure.SetAttr.code,
      id.mkString,
      0,
      name,
      value,
      true
    )

  def evalJs(code: String): F[String] =
    for {
      descriptor <- nextDescriptor()
      result <- stringRequests.request(
                  "eval:" + descriptor,
                  rpcSettings.requestTimeout,
                  () => ClientSideException("EvalJs timed out")
                )(pending => sendRequest(pending, Procedure.EvalJs.code, descriptor, code))
    } yield result

  def resetForm(id: Id): F[Unit] =
    send(Procedure.RestForm.code, id.mkString)

  def changePageUrl(pq: PathAndQuery): F[Unit] =
    send(Procedure.ChangePageUrl.code, pq.mkString)

  private[spoonbill] def changePageUrlAuthorized(pq: PathAndQuery, producer: () => F[Unit]): F[Unit] =
    sendWithProducer(Some(producer), () => true, false, OutputKind.Other, Procedure.ChangePageUrl.code, pq.mkString)

  def setEventCounter(id: Id, eventType: String, n: Int): F[Unit] =
    send(Procedure.SetEventCounter.code, id.mkString, eventType, n)

  /**
   * The first frame of a view. An unguarded view adds `true`: it confirms
   * each navigation once its route is published (`confirmNavigation`), so
   * its page may hold its user events until then. A page waits for no
   * confirmation unless its view said so, and a client that does not know
   * the flag passes it to a function that takes no argument.
   */
  def resetEventCounters(): F[Unit] =
    if (guarded) send(Procedure.ResetEventCounters.code)
    else send(Procedure.ResetEventCounters.code, true)

  private[spoonbill] def readyForUserEvents(): F[Unit] =
    send(Procedure.ReadyForUserEvents.code, recoversView)

  def reload(): F[Unit] =
    send(Procedure.Reload.code)

  // Only for a plain socket already retired under renderPublication.
  // Its entire backlog belongs to the old page, so drop it at once.
  // Stream.collect would otherwise check and skip it frame by frame.
  private[internal] def reloadAfterStorageFailure(): F[Unit] =
    outgoingQueue.dequeueAll().flatMap(_ => reload())

  def reloadCss(): F[Unit] =
    send(Procedure.ReloadCss.code)

  def extractEventData(dem: DomEventMessage): F[String] =
    for {
      descriptor <- nextDescriptor()
      _ <- Effect[F].delay {
             reporter.debug(
               s"ExtractEventData request: id=${dem.target.mkString} type=${dem.eventType} descriptor=$descriptor"
             )
           }
      result <- stringRequests.request(
                  "event:" + descriptor,
                  rpcSettings.eventDataTimeout,
                  () => ClientSideException("ExtractEventData timed out")
                )(pending =>
                  sendRequest(pending, Procedure.ExtractEventData.code, descriptor, dem.target.mkString, dem.eventType)
                )
      _ <- Effect[F].delay {
             reporter.debug(s"ExtractEventData response: descriptor=$descriptor length=${result.length}")
           }
    } yield result

  def performDomChanges(f: ChangesPerformer => Unit): F[Unit] = performDomChangesWithProducer(f, None)

  private[spoonbill] def performDomChangesAccepted(f: ChangesPerformer => Unit, accepted: () => Unit): F[Unit] =
    performDomChangesWithProducer(f, None, onPublished = accepted)

  private[spoonbill] def performDomChangesAuthorized(
    f: ChangesPerformer => Unit,
    producer: () => F[Unit],
    onPublished: () => Unit = () => ()
  ): F[Unit] =
    performDomChangesWithProducer(f, Some(producer), onPublished = onPublished)

  private[spoonbill] def resetDomChangesAuthorized(
    f: ChangesPerformer => Unit,
    producer: () => F[Unit],
    onPublished: () => Unit = () => ()
  ): F[Unit] =
    performDomChangesWithProducer(f, Some(producer), reset = true, onPublished = onPublished)

  private def performDomChangesWithProducer(
    f: ChangesPerformer => Unit,
    producer: Option[() => F[Unit]],
    reset: Boolean = false,
    onPublished: () => Unit = () => ()
  ): F[Unit] = {
    def diff = {
      val timeStart = System.nanoTime()
      val sb        = remoteDomChangesPerformer.buffer
      val result = try {
        sb.append('[')
        sb.append(Procedure.ModifyDom.codeString)
        sb.append(',')
        f(remoteDomChangesPerformer)
        sb.update(sb.length - 1, ' ') // replace last comma to space
        sb.append(']')
        sb.result()
      } finally sb.clear()
      val timeEnd   = System.nanoTime()
      val timeTotal = timeEnd - timeStart
      Metrics.MaxDiffNanos.update(prev => Math.max(prev, timeTotal))
      Metrics.MinDiffNanos.update(prev => if (prev == 0) timeTotal else Math.min(prev, timeTotal))
      avgDiffTime.set((avgDiffTime.get + timeTotal) / 2)
      result
    }
    for {
      _ <- sensitiveRuntime.revalidateActive()
      // Switch to blocking context if rendering is slow
      result <- if (avgDiffTime.get() > HeavyRenderThresholdNanos) Effect[F].blocking(diff) else Effect[F].delay(diff)
      _      <- sendRaw(result, OutputKind.Render, producer = producer, resetView = reset, onPublished = onPublished)
    } yield ()
  }

  def resolveFile(descriptor: String, file: Stream[F, Bytes]): F[Unit] =
    fileRequests.complete(descriptor, Right(file)).flatMap {
      case true  => Effect[F].unit
      case false => file.cancel()
    }

  def resolveFileNames(descriptor: String, handler: List[(String, Long)]): F[Unit] =
    fileNameRequests.complete(descriptor, Right(handler)).unit

  def resolveFormData(descriptor: String, formData: Either[Throwable, FormData]): F[Unit] =
    formRequests.complete(descriptor, formData.left.map(_ => ClientSideException("Browser form transfer failed"))).unit

  def registerCustomCallback(name: String)(f: String => F[Unit]): F[Unit] =
    Effect[F].delay {
      customCallbacks.put(name, f)
      ()
    }

  private def unescapeJsonString(s: String): String = {
    val sb  = new mutable.StringBuilder()
    var i   = 1
    val len = s.length - 1
    while (i < len) {
      val c             = s.charAt(i)
      var charsConsumed = 0
      if (c != '\\') {
        charsConsumed = 1
        sb.append(c)
      } else {
        charsConsumed = 2
        (s.charAt(i + 1): @switch) match {
          case '\\' => sb.append('\\')
          case '"'  => sb.append('"')
          case 'b'  => sb.append('\b')
          case 'f'  => sb.append('\f')
          case 'n'  => sb.append('\n')
          case 'r'  => sb.append('\r')
          case 't'  => sb.append('\t')
          case 'u' =>
            val code = s.substring(i + 2, i + 6)
            charsConsumed = 6
            sb.append(Integer.parseInt(code, 16).toChar)
        }
      }
      i += charsConsumed
    }
    sb.result()
  }

  private def parseMessage(json: String) =
    try {
      val tokens = json
        .substring(1, json.length - 1) // remove brackets
        .split(",", 2)                 // split to tokens
      val callbackType = tokens(0).toInt
      val args =
        if (tokens.length > 1) unescapeJsonString(tokens(1))
        else ""
      if (callbackType == CallbackType.DomEvent.code) {
        // Action submissions can contain credentials. Log metadata only.
        reporter.debug("DOM event received")
      }
      if (callbackType == CallbackType.ViewEvent.code) {
        val fields = args.split(":", 4)
        if (!publishesRevisions || fields.length != 4 || fields(0) != actionConnectionId.toString)
          throw new IllegalArgumentException("Invalid view callback")
        val revision = fields(1).toLongOption
          .filter(value => value >= 0L && value <= 9007199254740991L)
          .getOrElse(throw new IllegalArgumentException("Invalid view revision"))
        val innerCode = fields(2).toIntOption
          .filter(ViewCallbackCodes.contains)
          .getOrElse(throw new IllegalArgumentException("Invalid view callback"))
        Incoming(innerCode, fields(3), Some(revision))
      } else {
        if (recoversView && ViewCallbackCodes.contains(callbackType))
          throw new IllegalArgumentException("View callback requires a revision")
        Incoming(callbackType, args)
      }
    } catch { case NonFatal(_) => throw new IllegalArgumentException("Invalid protocol frame") }

  // Keep pulling independently of user handlers. Stream.sort's demand-based
  // routing cannot guarantee progress when a serial handler awaits a reply.
  guardedRacks.foreach { queues =>
    incomingMessages.foreach { message =>
      Effect[F].delay {
        if (message.length > 16384 || message.getBytes(StandardCharsets.UTF_8).length > 16384)
          throw new IllegalArgumentException("Incoming session frame exceeds its limit")
        val parsed = parseMessage(message)
        // Stamp at transport arrival, before independent racks can delay user
        // admission. A recovery callback may overtake an unread DOM rack item.
        if (parsed.code == CallbackType.SensitiveDeparture.code) {
          val counter = departureCounter(parsed.args)
          advanceConnection(Connection.depart(_, counter))
        }
        if (!queues(rack(parsed)).offerUnsafe(parsed.copy(departure = connection.departure)))
          throw new SessionAccessDenied
      }
    }.flatMap(_ => close())
      .recoverF { case error =>
        // The input loop reports this failure. Preserve it for DOM and
        // history readers, but stop the private client loop without asking
        // its own error handler to report the same failure again.
        queues.last.unsafeClose()
        queues.init.foreach(_.failUnsafe(error))
        close().recover { case NonFatal(cleanup) =>
          if (cleanup ne error) error.addSuppressed(cleanup)
        }.flatMap(_ => Effect[F].fail(error))
      }
      .runAsyncForget
  }

  rawClientMessages.foreach {
    case _ if Connection.replacing(connection) => Effect[F].unit
    case Incoming(CallbackType.SensitiveDeparture.code, args, _, _) =>
      recoverSensitiveDeparture(args)
    case Incoming(CallbackType.SensitiveAcknowledgment.code, args, _, _) =>
      sensitiveCallback(args, acknowledge = true)
    case Incoming(CallbackType.SensitiveCleared.code, args, _, _) =>
      sensitiveCallback(args, acknowledge = false)
    case Incoming(CallbackType.Heartbeat.code, _, _, _) =>
      heartbeatLimit match {
        case Some(_) =>
          sendRaw("[16]", protectedOutput = false)
        case None =>
          Effect[F].unit
      }
    case Incoming(CallbackType.ExtractPropertyResponse.code, args, _, _) =>
      val Array(descriptor, propertyType, value) = args.split(":", 3)
      reporter.debug("Browser property reply received")
      propertyType.toIntOption match {
        case Some(PropertyType.Error.code) =>
          stringRequests
            .complete("property:" + descriptor, Left(ClientSideException("Browser property extraction failed")))
            .unit
        case Some(code) if code >= PropertyType.String.code && code <= PropertyType.Object.code =>
          stringRequests.complete("property:" + descriptor, Right(value)).unit
        case _ => Effect[F].fail(ClientSideException("Invalid browser property reply"))
      }
    case Incoming(CallbackType.ExtractEventDataResponse.code, args, _, _) =>
      val Array(descriptor, value) = args.split(":", 2)
      stringRequests.complete("event:" + descriptor, Right(value)).unit
    case Incoming(CallbackType.EvalJsResponse.code, args, _, _) =>
      val Array(descriptor, status, json) = args.split(":", 3)
      status.toIntOption match {
        case Some(EvalJsStatus.Success.code) => stringRequests.complete("eval:" + descriptor, Right(json)).unit
        case Some(EvalJsStatus.Failure.code) =>
          stringRequests.complete("eval:" + descriptor, Left(ClientSideException("Browser evaluation failed"))).unit
        case _ => Effect[F].fail(ClientSideException("Invalid browser evaluation reply"))
      }
    case Incoming(CallbackType.CustomCallback.code, args, revision, departure) =>
      val Array(name, arg) = args.split(":", 2)
      customCallbacks.get(name) match {
        case Some(f) =>
          // Enqueue without awaiting here: a subsequent transport reply may be
          // needed by the user action currently owning the execution queue.
          Effect[F].delay {
            runBrowserAction(f(arg), revision, departure, Connection.Input.Callback)
              .recover { case error if lostOwner(error) => () }
              .runAsyncForget
          }
        case None => Effect[F].unit
      }
    case Incoming(callbackType, args, _, _) =>
      Effect[F].fail(UnknownCallbackException(callbackType, "<redacted>"))
  }.recoverF { case error =>
    def finish: F[Unit] = if (lostOwner(error)) Effect[F].unit else Effect[F].fail(error)
    if (Connection.closesOnFailedInput(guarded, resumes)) close().flatMap(_ => finish)
    else finish
  }.runAsyncForget

  private def departureCounter(args: String): Long = {
    if (!guarded || !args.matches("[1-9][0-9]{0,15}")) throw new SessionAccessDenied
    val counter = args.toLong
    if (counter > 9007199254740991L) throw new SessionAccessDenied
    counter
  }

  private def recoverSensitiveDeparture(args: String): F[Unit] =
    Effect[F].delay {
      val counter = departureCounter(args)
      Option.when(reserveConnection(Connection.handleDeparture(_, counter)))(counter)
    }.flatMap {
      case None          => Effect[F].unit
      case Some(counter) =>
        // Release an outstanding disclosure before joining its execution queue.
        sensitiveRuntime.clearAll(spoonbill.core.sensitive.ClearReason.Navigation).flatMap { _ =>
          // Do not await the queued job on the control rack: the preceding user
          // action may still require an ordinary browser RPC reply from this rack.
          Effect[F].delay {
            runUserAction {
              sensitiveRuntime
                .clearAll(spoonbill.core.sensitive.ClearReason.Navigation)
                .flatMap(_ => sendRaw(s"[25,$counter]", rejectIfFull = true))
            }.recoverF { case error => close().flatMap(_ => Effect[F].fail(error)) }.runAsyncForget
          }
        }
    }

  private def sensitiveCallback(args: String, acknowledge: Boolean): F[Unit] = {
    import spoonbill.sensitive.*
    val fields = args.split(":", -1)
    if (fields.length != (if (acknowledge) 4 else 3) || fields(0) != actionConnectionId.toString)
      Effect[F].fail(new SessionAccessDenied)
    else
      (scala.util.Try(UUID.fromString(fields(1))).toOption, RegionId.parse(fields(2))) match {
        case (Some(id), Right(region)) if !acknowledge =>
          sensitiveRuntime.browserCleared(PresentationId.fromUuid(id), region)
        case (Some(id), Right(region)) if Set("ok", "failed").contains(fields(3)) =>
          sensitiveRuntime.acknowledge(PresentationId.fromUuid(id), region, fields(3) == "ok")
        case _ => Effect[F].fail(new SessionAccessDenied)
      }
  }
}

object Frontend {

  /** What a frame of a view is, for the delivery of a long-polling page. */
  enum FrameKind {

    /** A DOM patch. */
    case Dom

    /** A browser command that the view waits for. It can expire. */
    case Command

    /** Any other frame. */
    case Other
  }

  /**
   * One frame of a view, with its kind, and for a command whether the view
   * still waits for its answer.
   */
  final case class OutgoingFrame(message: String, kind: FrameKind, awaited: () => Boolean) {
    override def toString: String = s"OutgoingFrame($kind, <redacted>)"
  }

  /** A browser event without a view revision, for a view that resumes. It is refused and reported. */
  private case object UnrevisedBrowserEvent
      extends RuntimeException("Browser event without a view revision")
      with scala.util.control.NoStackTrace

  /**
   * A browser event stamped with a revision that is too old for it. It is
   * discarded, never rebound to the newer DOM. It is distinct from a future
   * or invalid revision and from failed authorization, which close.
   */
  private[spoonbill] case object ObsoleteBrowserEvent
      extends RuntimeException("Obsolete browser event")
      with scala.util.control.NoStackTrace

  /** How an obsolete revision is handled. */
  private enum ObsoleteRevision {

    /** Deny and close: history and programmatic transitions stay strict. */
    case Deny

    /** Discard the browser event; the valid connection stays open. */
    case Discard

    /** Check only that this connection published the revision. */
    case BoundsOnly
  }

  /** Receives one materialized output; never a reusable permission. */
  trait OutputAdmission[F[_]] {
    def apply[A](output: A): F[A]
    private[spoonbill] def lostOwner(error: Throwable): Boolean = false
  }

  /**
   * Installed only by the guarded runtime. The final admission checks current
   * and producer presentation plus ownership in one authority observation.
   */
  private[spoonbill] trait FusedOutputAuthorization[F[_]] extends (() => F[Unit]) with OutputAdmission[F]

  /**
   * Installed only by the guarded runtime for single-owner views. One fresh
   * authority observation checks both the current and the produced
   * presentation, so the release barrier needs no separate current check.
   */
  private[spoonbill] trait CompleteOutputAuthorization[F[_]] extends (() => F[Unit])

  /**
   * Positive bounded waits; zero/negative values never disable RPC deadlines.
   * The file timeout covers waiting for an incoming transfer to be supplied,
   * not the application-controlled duration of consuming its stream.
   */
  final case class RpcSettings(
    requestTimeout: FiniteDuration = 5.seconds,
    propertyTimeout: FiniteDuration = 5.seconds,
    eventDataTimeout: FiniteDuration = 5.seconds,
    fileTimeout: FiniteDuration = 30.seconds,
    maxPendingPerKind: Int = 128
  ) {
    require(
      List(requestTimeout, propertyTimeout, eventDataTimeout, fileTimeout).forall(value =>
        value.toMillis > 0 && value <= 5.minutes
      ),
      "Browser RPC deadlines must be positive and at most five minutes"
    )
    require(maxPendingPerKind > 0 && maxPendingPerKind <= 4096, "Invalid pending browser RPC limit")
  }

  /**
   * Trusted scheduling hook; cancel must be safe after expiry. The default uses
   * the framework scheduler. Tests can advance deadlines without sleeps.
   */
  trait RpcDeadlineScheduler {
    def schedule(delay: FiniteDuration)(expire: () => Unit): () => Unit
  }

  private def positiveTimeout(property: String, fallback: FiniteDuration): FiniteDuration =
    Option(System.getProperty(property))
      .flatMap(_.toLongOption)
      .filter(value => value > 0 && value <= 5.minutes.toMillis)
      .map(_.millis)
      .getOrElse(fallback)

  private def defaultRpcSettings: RpcSettings = RpcSettings(
    requestTimeout = positiveTimeout("spoonbill.browserRpcTimeoutMillis", 5.seconds),
    propertyTimeout = positiveTimeout("spoonbill.extractPropertyTimeoutMillis", 5.seconds),
    eventDataTimeout = positiveTimeout("spoonbill.extractEventDataTimeoutMillis", 5.seconds),
    fileTimeout = positiveTimeout("spoonbill.fileRpcTimeoutMillis", 30.seconds)
  )

  // Compiled once: these run for every browser event and outgoing frame.
  private val DomEventTarget        = java.util.regex.Pattern.compile("[0-9]+(_[0-9]+)*")
  private val DomEventType          = java.util.regex.Pattern.compile("[A-Za-z][A-Za-z0-9_.-]*")
  private val ControlProcedureCodes = Set(0, 1, 9, 16, 17)
  private val ViewCallbackCodes     = Set(0, 1, 3)

  /** Header/parser failures must never include the credential-bearing frame. */
  private[spoonbill] def decodeDomEvent(args: String): DomEventMessage = {
    val parts   = args.split(":", 4)
    def invalid = new IllegalArgumentException("Invalid DOM event")
    if (
      parts.length < 3 || parts(1).length > 128 || parts(2).length > 96 ||
      !DomEventTarget.matcher(parts(1)).matches() || !DomEventType.matcher(parts(2)).matches()
    )
      throw invalid
    val counter = parts(0).toIntOption.filter(_ >= 0).getOrElse(throw invalid)
    val target  = scala.util.Try(Id(parts(1))).toOption.getOrElse(throw invalid)
    val submission =
      if (parts.length == 4 && parts(2) == "submit") Some(FormSubmission.decode(parts(3)))
      else None
    DomEventMessage(counter, target, parts(2), submission)
  }

  final case class DomEventMessage(
    eventCounter: Int,
    target: Id,
    eventType: String,
    private[spoonbill] val submission: Option[Either[FormSubmission.InvalidSubmission, FormSubmission]] = None,
    private[spoonbill] val renderRevision: Option[Long] = None,
    private[spoonbill] val sensitiveDeparture: Long = 0L
  ) {
    override def toString: String = s"DomEventMessage($eventCounter,$target,$eventType,<redacted>)"
  }

  /**
   * @param sensitiveNavigation
   *   the number of the navigation in a guarded view, confirmed after its
   *   route is published and sensitive presentations are cleared
   * @param confirmedNavigation
   *   the number of the navigation in an unguarded view, confirmed after its
   *   route is published
   */
  final case class BrowserHistoryMessage(
    path: PathAndQuery,
    renderRevision: Option[Long],
    sensitiveNavigation: Option[Long] = None,
    confirmedNavigation: Option[Long] = None
  )

  sealed abstract class Procedure(final val code: Int) {
    final val codeString = code.toString
  }

  object Procedure {
    case object SetEventCounter             extends Procedure(0)  // (id, eventType, n)
    case object Reload                      extends Procedure(1)  // ()
    case object ListenEvent                 extends Procedure(2)  // (type, preventDefault)
    case object ExtractProperty             extends Procedure(3)  // (id, propertyName, descriptor)
    case object ModifyDom                   extends Procedure(4)  // (commands)
    case object Focus                       extends Procedure(5)  // (id) {
    case object ChangePageUrl               extends Procedure(6)  // (path)
    case object UploadForm                  extends Procedure(7)  // (id, descriptor)
    case object ReloadCss                   extends Procedure(8)  // ()
    case object KeepAlive                   extends Procedure(9)  // ()
    case object EvalJs                      extends Procedure(10) // (code)
    case object ExtractEventData            extends Procedure(11) // (descriptor, id, eventType)
    case object ListFiles                   extends Procedure(12) // (id, descriptor)
    case object UploadFile                  extends Procedure(13) // (id, descriptor, fileName)
    case object RestForm                    extends Procedure(14) // (id)
    case object DownloadFile                extends Procedure(15) // (descriptor, fileName)
    case object Heartbeat                   extends Procedure(16) // ()
    case object ResetEventCounters          extends Procedure(17) // ()
    case object CompleteAuthentication      extends Procedure(18) // (restricted completion id; no credential)
    case object ResetView                   extends Procedure(19) // (owner epoch, connection, render revision, full DOM)
    case object PatchView                   extends Procedure(20) // (connection, previous revision, next revision, DOM diff)
    case object ReadyForUserEvents          extends Procedure(21) // (requires durable baseline)
    case object PresentSensitive            extends Procedure(22)
    case object ClearSensitive              extends Procedure(23)
    case object SensitiveNavigationComplete extends Procedure(24) // (navigation); also confirms an unguarded navigation
    case object SensitiveDepartureComplete  extends Procedure(25)
    case object RecoverAuthentication       extends Procedure(26) // (ceremony lookup only; ordinary authorization required)

    val All = Set(
      SetEventCounter,
      Reload,
      ListenEvent,
      ExtractProperty,
      ModifyDom,
      Focus,
      ChangePageUrl,
      UploadForm,
      ReloadCss,
      KeepAlive,
      EvalJs,
      ExtractEventData,
      ListFiles,
      UploadFile,
      RestForm,
      DownloadFile,
      Heartbeat,
      ResetEventCounters,
      CompleteAuthentication,
      ResetView,
      PatchView,
      ReadyForUserEvents,
      PresentSensitive,
      ClearSensitive,
      SensitiveNavigationComplete,
      SensitiveDepartureComplete
    )

    def apply(n: Int): Option[Procedure] =
      All.find(_.code == n)
  }

  sealed abstract class ModifyDomProcedure(final val code: Int, final val operandCount: Int) {
    final val codeString = code.toString
  }

  object ModifyDomProcedure {
    case object Create      extends ModifyDomProcedure(0, 4) // (id, childId, xmlNs, tag)
    case object CreateText  extends ModifyDomProcedure(1, 3) // (id, childId, text)
    case object Remove      extends ModifyDomProcedure(2, 2) // (id, childId)
    case object SetAttr     extends ModifyDomProcedure(3, 5) // (id, xmlNs, name, value, isProperty)
    case object RemoveAttr  extends ModifyDomProcedure(4, 4) // (id, xmlNs, name, isProperty)
    case object SetStyle    extends ModifyDomProcedure(5, 3) // (id, name, value)
    case object RemoveStyle extends ModifyDomProcedure(6, 2) // (id, name)
  }

  sealed abstract class PropertyType(final val code: Int)

  object PropertyType {
    case object String  extends PropertyType(0)
    case object Number  extends PropertyType(1)
    case object Boolean extends PropertyType(2)
    case object Object  extends PropertyType(3)
    case object Error   extends PropertyType(4)
  }

  sealed abstract class EvalJsStatus(final val code: Int)

  object EvalJsStatus {
    case object Success extends EvalJsStatus(0)
    case object Failure extends EvalJsStatus(1)
  }

  sealed abstract class CallbackType(final val code: Int)

  object CallbackType {
    case object DomEvent                 extends CallbackType(0) // `$eventCounter:$elementId:$eventType`
    case object CustomCallback           extends CallbackType(1) // `$name:arg`
    case object ExtractPropertyResponse  extends CallbackType(2) // `$descriptor:$value`
    case object History                  extends CallbackType(3) // URL
    case object EvalJsResponse           extends CallbackType(4) // `$descriptor:$status:$value`
    case object ExtractEventDataResponse extends CallbackType(5) // `$descriptor:$dataJson`
    case object Heartbeat                extends CallbackType(6) // `$descriptor:$anyvalue`
    case object ViewEvent                extends CallbackType(7) // connection:revision:callback:args
    case object SensitiveAcknowledgment  extends CallbackType(8)
    case object SensitiveCleared         extends CallbackType(9)
    case object SensitiveDeparture       extends CallbackType(10)

    final val All = Set(
      DomEvent,
      CustomCallback,
      ExtractPropertyResponse,
      History,
      EvalJsResponse,
      ExtractEventDataResponse,
      Heartbeat,
      ViewEvent,
      SensitiveAcknowledgment,
      SensitiveCleared,
      SensitiveDeparture
    )

    def apply(n: Int): Option[CallbackType] =
      All.find(_.code == n)
  }

  case class ClientSideException(message: String) extends Exception(message)
  case class UnknownCallbackException(callbackType: Int, args: String)
      extends Exception(s"Unknown callback $callbackType with args '$args' received")

  private final class DownloadCanceled
      extends java.util.concurrent.CancellationException("Download canceled") with scala.util.control.NoStackTrace

  final case class DownloadFileMeta[F[_]: Effect](stream: Stream[F, Bytes], size: Option[Long], mimeType: String)

  final val ReloadMessage: String     = "[1]"
  // A frame that changes nothing. A long poll answers with it in place of a kept
  // command that expired, under the same number.
  final val KeepAliveMessage: String  = "[9]"
  final val HeavyRenderThresholdNanos = 50000000L
}
