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
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.concurrent.TrieMap
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.effect.{AsyncTable, Effect, Scheduler, Stream}
import spoonbill.effect.syntax.*
import spoonbill.internal.{ApplicationInstance, ExtensionRuntime}
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.server.{
  SessionAccessControl,
  SessionAccessDenied,
  SessionMode,
  SpoonbillServiceConfig
}
import spoonbill.server.internal.Cookies
import spoonbill.state.{PresentationStore, StateDeserializer, StateSerializer, StateStorage}
import spoonbill.state.ownership.{GuardedPage, PageStore, StateRepository}
import spoonbill.state.ownership.StorageProtocol.{Millis, PageRef}
import spoonbill.web.{PathAndQuery, Request}
import spoonbill.web.Request.Head

private[spoonbill] final class SessionsService[F[_]: Effect, S: StateSerializer: StateDeserializer, M](
  private[services] val config: SpoonbillServiceConfig[F, S, M],
  private[services] val pageService: PageService[F, S, M],
  requiredTiming: Option[SessionsService.RequiredTiming[F]] = None,
  idleTiming: Option[SessionsService.IdleTiming[F]] = None,
  // The clock of the fresh-page records. It chooses between a view and a
  // reload; it never decides that a removal is safe.
  nanoTime: () => Long = () => System.nanoTime(),
  drainTiming: Option[SessionsService.RequiredTiming[F]] = None,
  // The storage that the service makes for a custom guard that brings none. Only tests pass it.
  ownStorage: Option[StateStorage.DefaultStateStorage[F, S]] = None,
  pageStore: Option[PageStore[F]] = None,
  guardedPages: Option[ManagedPageService.GuardedPages[F]] = None,
  // Only key-only lifecycle fixtures can inject a store by session id.
  suppliedStorage: Option[StateStorage[F, S]] = None
) {

  private[services] val reporter = SessionReporter(config.reporter)
  import reporter.Implicit
  private val ownsPages = pageStore.nonEmpty || guardedPages.nonEmpty
  private[services] val projectedPages = guardedPages.exists(_.projected)

  // The owner fiber, component drain and bounded cleanup must all be able
  // to resume when the application executor has stopped accepting tasks.
  private[services] lazy val viewExecutionContext: ExecutionContext =
    if (!ownsPages) config.executionContext
    else new ExecutionContext {
      def execute(task: Runnable): Unit =
        try config.executionContext.execute(task)
        catch { case _: RejectedExecutionException => ExecutionContext.parasitic.execute(task) }
      def reportFailure(error: Throwable): Unit = config.executionContext.reportFailure(error)
    }

  type App        = ApplicationInstance[F, S, M]
  type Extensions = ExtensionRuntime[F, S, M]

  private sealed trait SessionStores
  private final case class OwnedStore(
    pages: PageStore[F],
    freshFor: Millis,
    guard: Option[(SessionAccessControl[F, S], ManagedPageService.GuardedPages[F])] = None
  ) extends SessionStores
  private final case class LegacyStore(storage: StateStorage[F, S]) extends SessionStores {
    val freshPages = new FreshPageRegistry(storage, config.sessionIdleTimeout.toNanos, nanoTime, reporter)
  }
  private final case class GuardedStore(
    access: SessionAccessControl[F, S],
    presentation: PresentationStore[F, S],
    // Custom guards delegate removal to the service. Browser guards release
    // their own fenced leases and retain failed provider releases for maintenance.
    cleanup: Option[StateStorage[F, S]],
    own: Option[OwnStorage] = None
  ) extends SessionStores
  // The storage that the service made for a custom guard, and the records of its pages.
  private final case class OwnStorage(storage: StateStorage.DefaultStateStorage[F, S], pages: FreshPageRegistry[F, S])

  require(suppliedStorage.isEmpty || (!ownsPages && !config.sessionMode.isInstanceOf[SessionMode.BrowserAuth[?, ?]]),
    "A managed page service or browser coordinator owns its storage")
  private val stores: SessionStores = (pageStore, guardedPages) match {
    case (None, Some(guarded)) => config.sessionMode match {
      case SessionMode.CustomGuard(access, _) =>
        OwnedStore(guarded.pages, Millis(config.sessionIdleTimeout.toMillis), Some(access -> guarded))
      case _ => throw new IllegalArgumentException("Guarded pages require a custom guard without separate bootstrap storage")
    }
    case (Some(pages), None) =>
      require(pages != null && config.sessionMode == SessionMode.Legacy[F, S](),
        "Page ownership requires an unguarded service without a separate state storage")
      OwnedStore(pages, Millis(config.sessionIdleTimeout.toMillis))
    case (None, None) => configuredStores()
    case _ => throw new IllegalArgumentException("Only one page store may serve an application")
  }

  private def configuredStores(): SessionStores = config.sessionMode match {
    case SessionMode.Legacy() => LegacyStore(suppliedStorage.getOrElse(StateStorage[F, S]()))
    case SessionMode.CustomGuard(access, _) if suppliedStorage.isDefined =>
      GuardedStore(access, suppliedStorage.get, suppliedStorage)
    case SessionMode.CustomGuard(access, _) =>
      // As StateStorage.ephemeral makes it: in memory, also in development mode.
      val storage = ownStorage.getOrElse(new StateStorage.DefaultStateStorage[F, S](5000, allowDevMode = false))
      val pages =
        new FreshPageRegistry(storage, config.sessionIdleTimeout.toNanos, nanoTime, reporter, keepGone = 5000)
      GuardedStore(access, storage, Some(storage), Some(OwnStorage(storage, pages)))
    case SessionMode.BrowserAuth(bundle) => GuardedStore(bundle.access, bundle.presentationStore, None)
  }

  private[services] val apps = AsyncTable.unsafeCreateEmpty[F, Qsid, RegisteredView[App]]
  // Only a successful store claim can construct a view. Retiring generations
  // must not share a registry slot with a later render of the same key.
  private[services] lazy val ownedApps = TrieMap.empty[PageRef, (PageOwner[F], App)]

  def transportPage(qsid: Qsid, head: Head): Option[SessionPage] =
    RenderReference.read(qsid, head.pq) match {
      case RenderReference.Unbound if !ownsPages   => Some(SessionPage(qsid, None))
      case RenderReference.Bound(ref) if ownsPages => Some(SessionPage(qsid, Some(ref)))
      case _ => None
    }

  private def withOwner[A](ref: PageRef)(gone: => F[A])(run: App => F[A]): F[A] =
    Effect[F].delayAsync {
      ownedApps.get(ref) match {
        case Some((owner, app)) => owner.view.live.flatMap(ok => if (ok) run(app) else gone)
        case None               => gone
      }
    }

  def pageStoreStopped: Boolean = stores match {
    case OwnedStore(pages, _, _) => pages.isStopped
    case _                       => false
  }

  def ifLive[A](target: SessionPage)(gone: => F[A])(run: => F[A]): F[A] = target.reference match {
    case None      => run
    case Some(ref) => withOwner(ref)(gone)(_ => run)
  }

  def getApp(target: SessionPage): F[Option[App]] = target.reference match {
    case None      => getApp(target.qsid)
    case Some(ref) => withOwner[Option[App]](ref)(Effect[F].pure(None))(app => Effect[F].pure(Some(app)))
  }

  private type Metadata = SessionRegistryMachine.State[Qsid, ConnectionId, PathAndQuery]
  private val registryMonitor = new Object
  private var metadata = SessionRegistryMachine.State[Qsid, ConnectionId, PathAndQuery]()
  private def updateMetadata(change: Metadata => Metadata): Unit = registryMonitor.synchronized {
    metadata = change(metadata)
  }
  private[services] def claimAttachment(qsid: Qsid, connection: ConnectionId): Boolean = registryMonitor.synchronized {
    val (next, accepted) = SessionRegistryMachine.claim(metadata, qsid, connection)
    metadata = next
    accepted
  }
  private[services] def releaseAttachment(qsid: Qsid, connection: ConnectionId): Unit =
    updateMetadata(state => SessionRegistryMachine.release(state, qsid, connection))
  private[services] def recordRemovalFailure(qsid: Qsid): Unit =
    updateMetadata(state => SessionRegistryMachine.removalFailed(state, qsid))

  private def checkedApplicationPath(raw: String): PathAndQuery = {
    if (
      raw.length > 8192 || raw.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 8192 ||
      !raw.startsWith("/") || raw.startsWith("//") || raw.exists(c => c < ' ' || c == 127 || c == '\\' || c == '#')
    )
      throw new SessionAccessDenied
    val path =
      try PathAndQuery.fromString(raw)
      catch { case scala.util.control.NonFatal(_) => throw new SessionAccessDenied }
    if (path.startsWith("bridge")) throw new SessionAccessDenied
    path
  }

  private def checkedApplicationPath(path: PathAndQuery): PathAndQuery = {
    val rendered = path.mkString
    // The legacy renderer emits root queries as "?key=value". The structured
    // path is still absolute Root; normalize only that representation here.
    // Raw browser-supplied relative references must continue to be rejected.
    val absolute = if (path.asPath == PathAndQuery.Root && rendered.startsWith("?")) "/" + rendered else rendered
    checkedApplicationPath(absolute)
  }

  private[services] def applicationRequest(qsid: Qsid, current: Head): Head = {
    // Consume once before validating time or the current browser location.
    val bootstrap = registryMonitor.synchronized {
      val (next, value) = SessionRegistryMachine.take(metadata, qsid)
      metadata = next
      value
    }.filter { case (created, _) => SessionRegistryMachine.fresh(created, System.nanoTime(), 5.minutes.toNanos) }
      .map(_._2)
    val path = current.param("__spoonbill_location") match {
      // Current browser location takes precedence after client-side navigation.
      // It is untrusted routing input, checked by the same current state policy.
      case Some(raw) => checkedApplicationPath(raw)
      case None =>
        bootstrap.getOrElse {
          if (current.pq.startsWith("bridge")) throw SessionsService.MissingLocalView
          else checkedApplicationPath(current.pq)
        }
    }
    Request.withPathAndQuery(current, path)
  }

  private[services] def retryStorageRemoval(qsid: Qsid, stateStorage: StateStorage[F, S]): F[Unit] = Effect[F].delay {
    // Called only after claiming this attachment: a retry cannot race a newer
    // local owner. Keep external storage effects outside the metadata monitor.
    if (registryMonitor.synchronized(SessionRegistryMachine.needsRemoval(metadata, qsid))) {
      stateStorage.remove(qsid.deviceId, qsid.sessionId)
      updateMetadata(state => SessionRegistryMachine.removalSucceeded(state, qsid))
    }
    ()
  }

  def initSession(rh: Head): F[Qsid] =
    for {
      deviceId <- Cookies.deviceId(rh) match {
                    case Some(d) => Effect[F].pure(d)
                    case None    => config.idGenerator.generateDeviceId()
                  }
      sessionId <- config.idGenerator.generateSessionId()
    } yield {
      Qsid(deviceId, sessionId)
    }

  /** Render just the state when a test does not need an HTTP response. */
  def initAppState(qsid: Qsid, rh: Head): F[S] =
    renderPage(qsid, rh)((state, _) => Effect[F].pure(state))

  private def loadState(qsid: Qsid, rh: Head): F[S] =
    config.stateLoader(qsid.deviceId, rh).flatMap { state =>
      config.router.toState.lift(rh.pq).fold(Effect[F].pure(state))(f => f(state))
    }

  private[services] def renderPage[A](qsid: Qsid, rh: Head)(render: (S, Option[PageRef]) => F[A]): F[A] = stores match {
    case OwnedStore(pages, freshFor, guard) =>
      def load = guard match {
        case None => loadState(qsid, rh)
        case Some((access, _)) =>
          for {
            _     <- Effect[F].delay(checkedApplicationPath(rh.pq))
            state <- loadState(qsid, rh)
            _     <- required(access.authorizeHttp(rh, state))
            _     <- access.prepareHttp(qsid, rh, state).fold(Effect[F].unit)(required(_))
          } yield state
      }
      // The guard supplies its projection only when the socket opens.
      // Publish an empty marker for that namespace, never the HTTP state.
      val encoder: StateSerializer[S] =
        if (projectedPages) _ => Array.emptyByteArray else summon[StateSerializer[S]]
      pages.renderLoaded(qsid.viewKey, freshFor)(load) { (ref, state) =>
        render(state, Some(ref))
      }(using encoder).flatMap {
        case Right(response) => Effect[F].pure(response)
        case Left(reason)    => Effect[F].fail[A](new StateRepository.Rejected(reason))
      }
    case _ => renderByKey(qsid, rh)(state => render(state, None))
  }

  /**
   * A guarded page that can expire gets its full timeout once the HTTP
   * response is ready. Until then a slow render or a final access check can
   * still fail, and another render must not sweep its state.
   */
  private def renderByKey[A](qsid: Qsid, rh: Head)(render: S => F[A]): F[A] =
    for {
      bootstrapPath <- Effect[F].delay(Option.when(config.sessionMode.accessControl.nonEmpty)(checkedApplicationPath(rh.pq)))
      state <- loadState(qsid, rh)
      _ <- config.sessionMode.accessControl.fold(Effect[F].unit)(control => required(control.authorizeHttp(rh, state)))
      registered <- config.sessionMode.accessControl.flatMap(_.prepareHttp(qsid, rh, state))
                      .fold(Effect[F].pure(false))(required(_).map(_ => true))
      page <- stores match {
                case guarded: GuardedStore if guarded.own.nonEmpty && !registered =>
                  render(state).flatMap(page => storePage(qsid, state, registered, bootstrapPath).as(page))
                case _ =>
                  storePage(qsid, state, registered, bootstrapPath).flatMap(_ => render(state))
              }
    } yield page

  private def storePage(qsid: Qsid, state: S, registered: Boolean, bootstrapPath: Option[PathAndQuery]): F[Unit] =
    for {
      _ <- stores match {
             case _: OwnedStore => Effect[F].fail[Unit](new IllegalStateException("Missing page reservation"))
             case legacy: LegacyStore => legacy.freshPages.store(qsid, state)
             case guarded: GuardedStore =>
               guarded.own match {
                 case None =>
                   Effect[F].delayAsync(guarded.presentation.create(qsid.deviceId, qsid.sessionId, state)).map(_ => ())
                 // A page that the host has registered can have its view on
                 // another server, so this server cannot know that nothing has
                 // claimed it. It gets no record and does not expire.
                 case Some(own) =>
                   own.pages.renderAtOnce(qsid, record = !registered) {
                     own.storage.putAtOnce(qsid.deviceId, qsid.sessionId, state)
                   }
               }
           }
      _ <- Effect[F].delay {
             bootstrapPath.foreach { path =>
               registryMonitor.synchronized {
                 metadata = SessionRegistryMachine.remember(metadata, qsid, System.nanoTime(), path, 5000)
               }
             }
           }
    } yield ()

  def getApp(qsid: Qsid): F[Option[App]] =
    apps.getImmediately(qsid).map(_.collect { case RegisteredView.View(app) => app })

  private[services] def freshPageRecords: Int = stores match {
    case _: OwnedStore         => 0
    case legacy: LegacyStore   => legacy.freshPages.freshPageRecords
    case guarded: GuardedStore => guarded.own.fold(0)(_.pages.freshPageRecords)
  }

  private def cancelInput(incoming: Stream[F, String]): F[Unit] =
    Effect[F].delayAsync(incoming.cancel()).recover { case _ => () }

  private def reload(incoming: Stream[F, String]): F[SessionStart[F]] =
    cancelInput(incoming).map(_ => SessionStart.Reload[F](): SessionStart[F])

  /**
   * @param transport
   *   the transport of the attach. A poll gets the view only when it builds it.
   * @param page
   *   the page id of a poll. The view takes it as its connection id.
   * @param activity
   *   for a poll, the progress of its delivery: what resets the idle timer of
   *   the view, in place of the incoming messages
   * @param reference
   *   the exact server render selected by the request, separate from the browser cursor
   */
  def createAppIfNeeded(
    qsid: Qsid,
    rh: Head,
    incomingStream: Stream[F, String],
    transport: PollAdmissionMachine.Transport = PollAdmissionMachine.Transport.WebSocket,
    page: Option[UUID] = None,
    activity: Option[Stream[F, Unit]] = None,
    reference: Option[PageRef] = None
  ): F[SessionStart[F]] =
    stores match {
      case OwnedStore(_, _, Some((access, guarded))) =>
        reference match {
          case Some(ref) if ref.key == qsid.viewKey && transport == PollAdmissionMachine.Transport.WebSocket =>
            // Observation precedes the guard's setup deadline. A late reply
            // cannot open a guard or promote a now-different retained root.
            def observe = guarded.pages.guarded(ref, guarded.retention)
            val source = if (!guarded.pages.remote) observe
            else required[Option[GuardedPage[F]]](
              observe,
              late = Some(_.fold(Effect[F].unit)(_.release())),
              expired = () => SessionsService.MissingLocalView
            ).recoverF {
              case SessionsService.MissingLocalView => Effect[F].none[GuardedPage[F]]
              // No lifecycle owns the input yet. Preserve the observation error.
              case error => cancelInput(incomingStream) *> Effect[F].fail[Option[GuardedPage[F]]](error)
            }
            source.flatMap {
              case Some(owner) =>
                new GuardedSessionLifecycle(this, qsid, rh, incomingStream, access, Right(owner), None, None,
                  Some(guarded.pages)).start()
              case None => reload(incomingStream)
            }
          case _ => reload(incomingStream)
        }
      case OwnedStore(pages, _, None) =>
        reference match {
          case Some(ref) if ref.key == qsid.viewKey && transport == PollAdmissionMachine.Transport.Poll &&
              page.nonEmpty && activity.nonEmpty =>
            new LegacySessionLifecycle(this, qsid, incomingStream, transport, page, activity).startOwned(pages, ref)
          case _ => reload(incomingStream)
        }
      // A poll never builds the view of a guarded page, and leaves its
      // fresh-page record alone.
      case _: GuardedStore if transport == PollAdmissionMachine.Transport.Poll =>
        reload(incomingStream)
      case guarded: GuardedStore =>
        new GuardedSessionLifecycle(this, qsid, rh, incomingStream, guarded.access, Left(guarded.presentation), guarded.cleanup,
          guarded.own.map(_.pages)).start()
      case legacy: LegacyStore =>
        new LegacySessionLifecycle(this, qsid, incomingStream, transport, page, activity)
          .start(legacy.storage, legacy.freshPages)
    }

  /**
   * Mandatory checks have a bounded wait. A late successful open is released;
   * timeout cannot cancel an already-running external database operation.
   */
  private[services] def scheduleRequired(job: => F[Unit]): F[Scheduler.JobHandler[F, Unit]] = requiredTiming match {
    case Some(timing) => timing.scheduleOnce(10.seconds)(job)
    case None        => scheduler.scheduleOnce(10.seconds)(job)
  }

  /** A diagnostic deadline only: it neither cancels writes nor releases the attachment. */
  private[services] def scheduleDrainWarning(job: => F[Unit]): F[Scheduler.JobHandler[F, Unit]] = drainTiming match {
    case Some(timing) => timing.scheduleOnce(10.seconds)(job)
    case None        => scheduler.scheduleOnce(10.seconds)(job)
  }

  private[services] def unsafeScheduleIdle(job: => F[Unit]): Scheduler.JobHandler[F, Unit] = idleTiming match {
    case Some(timing) => timing.unsafeScheduleOnce(config.sessionIdleTimeout)(job)
    case None => scheduler.unsafeScheduleOnce(config.sessionIdleTimeout)(job)
  }
  private[services] def scheduleIdle(job: => F[Unit]): F[Scheduler.JobHandler[F, Unit]] = idleTiming match {
    case Some(timing) => timing.scheduleOnce(config.sessionIdleTimeout)(job)
    case None => scheduler.scheduleOnce(config.sessionIdleTimeout)(job)
  }

  private[services] def required[A](
    operation: => F[A],
    late: Option[A => F[Unit]] = None,
    expired: () => Throwable = () => new SessionAccessDenied
  ): F[A] =
    Effect[F].promiseF[A] { callback =>
      val completed = new AtomicBoolean(false)
      scheduleRequired {
          Effect[F].delay {
            // The deadline must not depend on the execution context of the
            // application: a bound has to end a wait when every worker of the
            // application is occupied. With `Future` it completes here, on
            // the timer thread. With cats-effect and ZIO the timer thread has
            // started this effect on the runtime of the effect.
            if (completed.compareAndSet(false, true)) callback(Left(expired()))
          }
        }
        .flatMap { timer =>
          def finish(result: Either[Throwable, A]): Unit =
            if (completed.compareAndSet(false, true)) {
              timer.unsafeCancel()
              callback(result)
            } else result.toOption.foreach(value => late.foreach(release => release(value).runAsyncForget))

          if (!ownsPages) Effect[F].delay(Effect[F].runAsync(Effect[F].delayAsync(operation))(finish))
          else dispatchRequired(operation)(finish)
        }
    }

  // Start from the owning fiber so setup inherits the request's effect-local
  // context. A deadline or loss signal must not wait for the child.
  private[services] def dispatchRequired[A](operation: => F[A])(finish: Effect.Promise[A]): F[Unit] =
    Effect[F].delayAsync {
      Effect[F].start {
        Effect[F].delayAsync(operation)
          .map[Either[Throwable, A]](Right(_)).recover { case error => Left(error) }
          .flatMap(result => Effect[F].delay(finish(result)))
      }(viewExecutionContext).unit
    }.recover { case error => finish(Left(error)) }

  /**
   * The time bound of extension `setup` and `onDestroy` calls. It is the same
   * bounded wait that guarded checks use, with its own error: an expired call
   * is not a denied access, and it is always reported.
   */
  private[services] val extensionBound: ExtensionRuntime.Bound[F] =
    new ExtensionRuntime.Bound[F] {
      def apply[A](operation: => F[A], late: A => F[Unit]): F[A] =
        required(operation, Some(late), () => new ExtensionRuntime.TimedOut)
    }

  // Both page hosts and BrowserAuth services can be replaced while an
  // extension still has a deadline. Borrow the runtime timer across runs.
  private[services] val scheduler = Scheduler[F]
}

private[spoonbill] object SessionsService {
  private[services] case object MissingLocalView extends RuntimeException("Local view is unavailable")

  /** Internal timing seam: expiry still executes the same effect on the scheduler's thread/runtime. */
  trait RequiredTiming[F[_]] {
    def scheduleOnce(delay: FiniteDuration)(job: => F[Unit]): F[Scheduler.JobHandler[F, Unit]]
  }
  /** Idle rearming keeps synchronous and effectful handle installation distinct. */
  trait IdleTiming[F[_]] {
    def unsafeScheduleOnce(delay: FiniteDuration)(job: => F[Unit]): Scheduler.JobHandler[F, Unit]
    def scheduleOnce(delay: FiniteDuration)(job: => F[Unit]): F[Scheduler.JobHandler[F, Unit]]
  }
}
