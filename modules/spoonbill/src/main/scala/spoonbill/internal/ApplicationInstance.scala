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

import spoonbill.*
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import spoonbill.*
import spoonbill.Context.*
import spoonbill.effect.{Effect, Queue, Reporter, Scheduler, StateCell}
import spoonbill.effect.syntax.*
import spoonbill.internal.Frontend.DomEventMessage
import spoonbill.state.StateDeserializer
import spoonbill.state.StateManager
import spoonbill.state.StateSerializer
import spoonbill.web.Path
import spoonbill.web.PathAndQuery
import avocet.Document
import avocet.Id
import avocet.StatefulRenderContext
import avocet.XmlNs
import avocet.events.{calculateEventPropagation, EventId}
import avocet.impl.DiffRenderContext
import avocet.impl.DiffRenderContext.ChangesPerformer
import scala.collection.concurrent.TrieMap
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

final class ApplicationInstance[
  F[_]: Effect,
  S: StateSerializer: StateDeserializer,
  M
](
  sessionId: Qsid,
  val frontend: Frontend[F],
  stateManager: StateManager[F],
  initialState: S,
  render: S => Document.Node[Binding[F, S, M]],
  rootPath: Path,
  router: Router[F, S],
  createMiscProxy: (
    StatefulRenderContext[Binding[F, S, M]],
    (StatefulRenderContext[Binding[F, S, M]], Binding[F, S, M]) => Unit
  ) => StatefulRenderContext[Binding[F, S, M]],
  scheduler: Scheduler[F],
  reporter: Reporter,
  recovery: PartialFunction[Throwable, S => S],
  delayedRender: FiniteDuration,
  awaitReady: Option[() => F[Unit]] = None,
  authorizeProduced: Option[S => F[Unit]] = None,
  captureProducedAuthorization: Option[S => (() => F[Unit])] = None,
  timerSettings: spoonbill.timer.TimerSettings = spoonbill.timer.TimerSettings(),
  timerDeadlines: Option[Frontend.RpcDeadlineScheduler] = None,
  timerClock: () => Long = () => System.nanoTime(),
  // Receives every top-level state write and every published message from the
  // creation of this instance. Nothing is recorded or buffered without it.
  observer: Option[ApplicationInstance.Observer[S, M]] = None,
  allowSessionRenderFiles: Boolean = true
)(implicit ec: ExecutionContext) { application =>

  import reporter.Implicit

  private def outputAuthorization(state: S): () => F[Unit] =
    captureProducedAuthorization.fold(() => authorizeProduced.fold(frontend.authorizeInteraction())(check => check(state)))(_(state))

  // A saved render is keyed only by session. Neither a guarded view nor
  // an owned page can use it, even if development mode changes at runtime.
  private val renderFiles =
    Option.when(allowSessionRenderFiles && !frontend.guarded)(new DevMode.ForRenderContext(sessionId))
  private val lifecycle = new StateCell(ApplicationLifecycleMachine.initial)
  private val initialized = scala.concurrent.Promise[Unit]()

  private def ensureActive(): Unit =
    if (!ApplicationLifecycleMachine.active(lifecycle.get)) throw new spoonbill.server.SessionAccessDenied

  private def initializationResult: F[Unit] = Effect[F].promise { callback =>
    initialized.future.onComplete(result => callback(result.toEither))(ExecutionContext.parasitic)
  }

  private val eventCounters = new TrieMap[(Id, String), Int]()
  private val stateQueue    = Queue[F, (Id, Any, Option[Effect.Promise[Unit]])]()
  private val publishedEventHandlers = new AtomicReference(Map.empty[EventId, Vector[DomEventMessage => F[Boolean]]])

  /**
   * Runs in the step that publishes a render. A view that checks user events
   * against its published revision stores the handlers of that render with it.
   */
  private def publish(handlers: Map[EventId, Vector[DomEventMessage => F[Boolean]]]): Unit = {
    if (frontend.publishesRevisions) publishedEventHandlers.set(handlers)
    acceptRender()
  }
  private val timers = new TimerRuntime[F](
    timerDeadlines.getOrElse(TimerRuntime.deadlineDriver(scheduler)),
    timerClock,
    ec,
    reporter,
    timerSettings
  )

  private val renderContext = renderFiles match {
    case Some(files) => files.restoreRenderContext[Binding[F, S, M]]()
    case None        => DiffRenderContext[Binding[F, S, M]]()
  }
  // The current candidate becomes the next baseline only after the frontend
  // accepts it. Failed rendering or publication must keep the previous DOM.
  // Initialization/renders are sequential; publication calls acceptRender before
  // its effect completes, so the next render observes this flag in that same chain.
  private var renderAccepted = false

  private def acceptRender(): Unit = {
    ensureActive()
    renderAccepted = true
    timers.acceptTimerRender()
  }

  private def abortRender(): Unit = {
    if (!renderAccepted) renderContext.reset()
    timers.abortRender()
  }

  val topLevelComponentInstance: ComponentInstance[F, S, M, S, Any, M] = {
    val eventRegistry = new EventRegistry[F](frontend)
    val component = new Component[F, S, Any, M](initialState, Component.TopLevelComponentId) {
      def render(parameters: Any, state: S): Document.Node[Binding[F, S, M]] =
        try {
          application.render(state)
        } catch {
          case e: MatchError =>
            Document.Node[Binding[F, S, M]] { rc =>
              reporter.error(s"Render is not defined for $state")
              rc.openNode(XmlNs.html, "html")
              rc.openNode(XmlNs.html, "body")
              rc.addTextNode("Render is not defined for the state. ")
              rc.addTextNode(e.getMessage())
              rc.closeNode("body")
              rc.closeNode("html")
            }
        }
    }
    val componentInstance = new ComponentInstance[F, S, M, S, Any, M](
      Id.TopLevel,
      sessionId,
      frontend,
      eventRegistry,
      stateManager,
      component,
      stateQueue,
      createMiscProxy,
      scheduler,
      reporter,
      { case ex: Throwable =>
        topLevelComponentInstance.browserAccess.transition(recovery(ex))
      },
      ec,
      timers = Some(timers)
    )
    // Subscribe before the instance can write or publish, so the observer
    // misses nothing. Without an observer a published message is dropped here.
    observer.foreach { target =>
      componentInstance.setEventsSubscription((message: M) => target.message(message))
      componentInstance.setStateSubscription(state => target.state(state))
    }
    componentInstance
  }

  stateManager.componentEdits.foreach(_.observe(
    // A cancelled writer can still commit. Use the single render loop,
    // without replaying the transition or announcing another state write.
    () => { stateQueue.offerUnsafe((Id.TopLevel, (), None)); () },
    error => {
      def report(message: String, cause: Throwable): Unit =
        try reporter.error(message, cause)
        catch { case scala.util.control.NonFatal(_) => () }
      closeAdmission()
      if (frontend.retireAfterStorageFailure(() => lifecycle.modify(ApplicationLifecycleMachine.retire))) {
        initialized.tryFailure(error)
        val stop = if (frontend.guarded || frontend.resuming) frontend.close() else frontend.reloadAfterStorageFailure()
        stop.recover { case cause => report("Unable to close or reload the remote view", cause) }.runAsyncForget
      }
      // The logical input can wake and destroy this application before
      // the storage observer runs. Preserve the reason for retirement.
      report("Remote view storage failed", error)
    }
  ))

  private def saveRenderContextIfNecessary(): F[Unit] = renderFiles match {
    case Some(files) if files.isActive => Effect[F].delay(files.saveRenderContext(renderContext))
    case _                             => Effect[F].unit
  }

  // Refused work still follows the normal failure path, including failing
  // render promises and retiring failed navigations. The service reports
  // the loss of its epoch once, independently of these individual tasks.
  private def reportInteractionFailure(message: => String, error: Throwable): Unit =
    if (!stateManager.lostOwner(error) && !frontend.lostOwner(error)) reporter.error(message, error)

  private def onState(maybeRenderCallback: Seq[Effect.Promise[Unit]]): F[Unit] = {
    // Both kinds of view confirm navigation after publication. An unguarded
    // render sends its own URL with the number of the last navigation.
    // Each navigation is confirmed once the patch is published and the
    // render is done, so a URL and a confirmation always belong to the display
    // that this render publishes (the third review of 2026-11-24).
    val navigations = maybeRenderCallback.collect { case turn: ComponentInstance.NavigationTurn => turn.navigation }.sorted
    (for {
      snapshot <- topLevelComponentInstance.stateSnapshot
      producedState = snapshot[S](Id.TopLevel).getOrElse(initialState)
      // Set page url if router exists
      _ <- router.fromState
             .lift(producedState)
             .fold(Effect[F].unit) { uri => authorizeProduced match {
               case Some(_) => frontend.changePageUrlAuthorized(rootPath ++ uri, outputAuthorization(producedState))
               case None => navigations.lastOption match {
                 case Some(navigation) => frontend.changeNavigationUrl(rootPath ++ uri, navigation)
                 case None             => frontend.changePageUrl(rootPath ++ uri)
               }
             }}
      _ <- Effect[F].delay {
             ensureActive()
             timers.beginRender()
             // Prepare render context
             if (renderAccepted) {
               renderContext.swap()
               renderAccepted = false
             }
             // Discard any rejected candidate while retaining the accepted baseline.
             renderContext.reset()
             // Perform rendering
             topLevelComponentInstance.applyRenderContext(
               parameters = (), // Boxed unit as parameter. Top level component doesn't need parameters
               snapshot = snapshot,
               rc = renderContext
             )
             // Avocet's DiffRenderContext expects the freshly-rendered document to be finalized
             // (flip the buffer + reset the id builder) before running `diff`.
             renderContext.finalizeDocument()
             timers.prepareRender()
           }
      // Infer and perform changes
      handlers = if (frontend.publishesRevisions) topLevelComponentInstance.allEventHandlers.toMap
        else Map.empty[EventId, Vector[DomEventMessage => F[Boolean]]]
      _ <- authorizeProduced match {
             case Some(_) =>
               frontend.performDomChangesAuthorized(
                 renderContext.diff,
                 outputAuthorization(producedState),
                 () => { publishedEventHandlers.set(handlers); acceptRender() }
               )
             case None => frontend.performDomChangesAccepted(renderContext.diff, () => publish(handlers))
           }
      _ <- Effect[F].delay { timers.flush(); topLevelComponentInstance.dropObsoleteMisc() }
      _ <- saveRenderContextIfNecessary()
      // The patch and the handlers of the routes are published, and the render
      // is done: confirm the navigations, before any later render sends a frame.
      _ <- navigations.foldLeft(Effect[F].unit)((sent, navigation) => sent.flatMap(_ => frontend.confirmNavigation(navigation)))
      // Make spoonbill ready to next render
      _ = maybeRenderCallback.foreach {
            case turn: ComponentInstance.NavigationTurn => turn.rendered()
            case callback                               => callback(Right(()))
          }
    } yield ()).recoverF { case error =>
      abortRender()
      maybeRenderCallback.foreach(_(Left(error)))
      Effect[F].fail(error)
    }
  }

  private def awaitReadiness: F[Unit] =
    awaitReady.fold(Effect[F].unit)(ready => Effect[F].delayAsync(ready()))
      .flatMap(_ => Effect[F].delay(ensureActive()))

  private def beforeInteraction: F[Unit] =
    awaitReadiness.flatMap(_ => frontend.authorizeInteraction())

  /**
   * A guarded frontend's action queue authorizes each action immediately
   * before running it, so the action itself only awaits readiness. Unguarded
   * actions run directly and keep their own interaction check.
   */
  private def beforeAdmittedInteraction: F[Unit] =
    if (frontend.guarded) awaitReadiness else beforeInteraction

  /** The state that the router makes of `path` from `current`, or none: then the state stays. */
  private def routed(path: PathAndQuery)(current: S): F[Option[S]] =
    router.toState
      .lift(path)
      .fold(Effect[F].delay(Option.empty[S]))(_(current).map(Some(_)))

  private def onHistory(message: Frontend.BrowserHistoryMessage): F[Unit] =
    message.confirmedNavigation.orElse(message.sensitiveNavigation) match {
      case Some(counter) => frontend.runUserAction(confirmedHistory(message, counter), message.renderRevision)
      case None =>
        frontend.runUserAction(
          beforeAdmittedInteraction.flatMap(_ => topLevelComponentInstance.updateFromHistory(routed(message.path))),
          message.renderRevision
        )
    }

  /**
   * A page drops user events until the view confirms the navigation, once
   * the render of the route has published its patch and its handlers. So a click
   * that the user made on the display that they left never meets the handlers
   * of either route. An unguarded render sends its URL with
   * the number of the navigation, and the page gives that URL to the entry
   * that the user chose; that render confirms the navigation once it has
   * published its patch (`onState`). A path that the router does not route changes nothing,
   * so no render confirms it: the view confirms it at once, and the entry
   * keeps its URL.
   *
   * A guarded view keeps its authorized URL and sensitive cleanup. A failed
   * navigation closes it without reopening input. An unguarded route that
   * fails, or whose render fails, retires the view: its routes,
   * handlers, callbacks, timers and renders start no more, also not the
   * history events that wait behind this one. Its page reloads at the URL
   * that it shows: a long-polling view closes, and its next poll is told to
   * reload; a WebSocket view tells its page to reload, and the reload ends the
   * socket. A denial counts as a failure too, unless the view is being torn
   * down: then its page learns from its transport (the code review of
   * 2026-11-24).
   */
  private def confirmedHistory(message: Frontend.BrowserHistoryMessage, counter: Long): F[Unit] =
    beforeAdmittedInteraction
      .flatMap(_ => topLevelComponentInstance.updateFromHistoryRendered(routed(message.path), counter))
      .flatMap(rendered => if (rendered) Effect[F].unit else frontend.confirmNavigation(counter))
      .recoverF {
        case _: spoonbill.server.SessionAccessDenied if tearingDown => Effect[F].unit
        case error if frontend.guarded => frontend.close().flatMap(_ => Effect[F].fail(error))
        case error =>
          reportInteractionFailure("Unable to route a history event", error)
          Effect[F]
            .delay {
              lifecycle.modify(ApplicationLifecycleMachine.retire)
              frontend.retire()
            }
            .flatMap(_ => if (frontend.resuming) frontend.close() else frontend.reload())
            .recover { case _ => () }
      }

  /**
   * Whether this view is being torn down, or was retired: its application is
   * not active, its admission is closed, or its frontend admits no work. A
   * denial of its work then needs no recovery.
   */
  private def tearingDown: Boolean =
    !ApplicationLifecycleMachine.active(lifecycle.get) || !topLevelComponentInstance.admits ||
      !frontend.interactionIsLive

  private def onEvent(dem: DomEventMessage): F[Unit] = {
    // The event's admission check authorized the first handler: only
    // synchronous revision and handler selection run in between. A later
    // handler starts after earlier user effects, which may have suspended, so
    // it observes current authority again.
    def aux(effects: List[DomEventMessage => F[Boolean]], admitted: Boolean): F[Unit] =
      effects match {
        case Nil => Effect[F].unit
        case effect :: xs =>
          val authorized = if (admitted) Effect[F].unit else frontend.authorizeInteraction()
          authorized.flatMap(_ => effect(dem)).flatMap { stopPropagation =>
            if (stopPropagation) Effect[F].unit
            else aux(xs, admitted = false)
          }
      }
    val k     = (dem.target, dem.eventType)
    val input = FrontendConnectionMachine.Input.DomEvent(dem.target)
    def process: F[Unit] = beforeAdmittedInteraction.flatMap(_ => Effect[F]
      .delay(eventCounters.getOrElse(k, 0))
      .flatMap { eventCounter =>
        if (eventCounter == dem.eventCounter) {
          // Capture bindings for the admitted revision atomically with render
          // publication. Release the lock before any user effect/browser RPC.
          frontend.selectFromPublishedBrowserView(dem.renderRevision, input) {
            val propagation = calculateEventPropagation(dem.target, dem.eventType)
            if (frontend.publishesRevisions) {
              val allHandlers = publishedEventHandlers.get()
              propagation.toList.flatMap(eventId => allHandlers.getOrElse(eventId, Vector.empty))
            } else {
              val allHandlers = topLevelComponentInstance.allEventHandlers
              propagation.toList.flatMap(eventId => allHandlers.getOrElse(eventId, Vector.empty))
            }
          }.flatMap { allEffects =>
            if (allEffects.nonEmpty) {
              for {
                _             <- aux(allEffects, admitted = true)
                newEventConter = dem.eventCounter + 1
                _             <- Effect[F].delay(eventCounters.put(k, newEventConter))
                _             <- frontend.setEventCounter(dem.target, dem.eventType, newEventConter)
              } yield ()
            } else Effect[F].unit
          }
        } else {
          Effect[F].unit
        }
      }
      .recover {
        // A newer render won during authorization. The event was discarded and
        // counted by the frontend; it is not an application error.
        case Frontend.ObsoleteBrowserEvent => ()
        case error                         => reportInteractionFailure(s"Unable to process event $dem", error)
      })
    if (frontend.guarded) frontend.runBrowserAction(process, dem.renderRevision, dem.sensitiveDeparture, input)
    else process.start.unit
  }

  // The render loop is the only reader of the state queue.
  private final val internalStateStream =
    stateQueue.stream

  private[spoonbill] def closeAdmission(): Unit = topLevelComponentInstance.closeAdmission()

  def destroy(): F[Unit] = for {
    _ <- Effect[F].delay {
           lifecycle.modify(ApplicationLifecycleMachine.destroy)
           initialized.tryFailure(new spoonbill.server.SessionAccessDenied)
           ()
         }
    _ <- stateQueue.close()
    // A closed queue is not rendered any more. The transitions that still wait
    // for their render fail here, so none of them waits for ever.
    unrendered <- stateQueue.dequeueAll()
    _ <- Effect[F].delay {
           unrendered.foreach(_._3.foreach { waiting =>
             // One waiter that throws must not keep the instance from closing.
             try waiting(Left(new spoonbill.server.SessionAccessDenied))
             catch { case scala.util.control.NonFatal(_) => () }
           })
         }
    _ <- topLevelComponentInstance.destroy()
  } yield ()

  private def startTimersWhenReady(): F[Unit] = awaitReady match {
    case None => Effect[F].delay { ensureActive(); timers.start() }
    case Some(_) =>
      Effect[F].start {
        awaitReadiness.flatMap(_ => Effect[F].delay { ensureActive(); timers.start() }).recover {
          case _: spoonbill.server.SessionAccessDenied => ()
          case error                                   => reporter.error("Unable to start render timers", error)
        }
      }.unit
  }

  def initialize()(implicit ec: ExecutionContext): F[Unit] = Effect[F].delayAsync {
    val ownsStart = new AtomicBoolean(false)
    Effect[F].guarantee(Effect[F].delayAsync {
      lifecycle.modify(ApplicationLifecycleMachine.initialize) match {
        case ApplicationLifecycleMachine.Initialization.Start =>
          ownsStart.set(true)
          Effect[F].delayAsync(initializeOnce()).flatMap { _ =>
            if (!lifecycle.modify(ApplicationLifecycleMachine.started))
              throw new spoonbill.server.SessionAccessDenied
            initialized.trySuccess(())
            initializationResult
          }.recoverF { case error =>
            lifecycle.modify(ApplicationLifecycleMachine.failed)
            initialized.tryFailure(error)
            initializationResult
          }
        case ApplicationLifecycleMachine.Initialization.Reject => Effect[F].fail(new spoonbill.server.SessionAccessDenied)
        case ApplicationLifecycleMachine.Initialization.Join => initializationResult
      }
    })(Effect[F].delay {
      // Native cancellation must also release callers joining startup.
      if (ownsStart.get() && lifecycle.modify(ApplicationLifecycleMachine.failed))
        initialized.tryFailure(new spoonbill.server.SessionAccessDenied)
      ()
    })
  }

  private def initializeOnce()(implicit ec: ExecutionContext): F[Unit] = {

    // If dev mode is enabled and active
    // CSS should be reloaded
    def reloadCssIfNecessary() =
      if (DevMode.isActive) frontend.reloadCss()
      else Effect[F].unit

    // Render current state using 'performDiff'.
    def render() =
      for {
        snapshot <- topLevelComponentInstance.stateSnapshot
        _ <- Effect[F].delay {
               ensureActive()
               timers.beginRender()
               topLevelComponentInstance.applyRenderContext((), renderContext, snapshot)
               // Avocet's DiffRenderContext expects the freshly-rendered document to be finalized
               // (flip the buffer + reset the id builder) before running `diff`.
               renderContext.finalizeDocument()
               timers.prepareRender()
             }
        handlers = if (frontend.publishesRevisions) topLevelComponentInstance.allEventHandlers.toMap
          else Map.empty[EventId, Vector[DomEventMessage => F[Boolean]]]
        _ <- frontend.performDomChangesAccepted(renderContext.diff, () => publish(handlers))
        _ <- Effect[F].delay { timers.flush(); topLevelComponentInstance.dropObsoleteMisc() }
        _ <- saveRenderContextIfNecessary()
      } yield ()

    // Initial render for the "pre-rendered page" startup path.
    //
    // We intentionally DO NOT run `diff` here:
    // - There is nothing to apply to the browser (the page is assumed to match the server render).
    // - Diffing against an empty rhs buffer can put Avocet's internal IdBuilder into an invalid state,
    //   which breaks subsequent renders (see Issue14Spec after the Avocet upgrade).
    def renderInitialState(): F[Unit] =
      for {
        snapshot <- topLevelComponentInstance.stateSnapshot
        _ <- Effect[F].delay {
               ensureActive()
               timers.beginRender()
               if (frontend.recoversView) {
                 // The client resets to this empty root, so no prior DOM,
                 // patch history or process-local buffer is trusted.
                 renderContext.openNode(XmlNs.html, "html")
                 renderContext.closeNode("html")
                 renderContext.finalizeDocument()
                 renderContext.swap()
                 renderContext.reset()
               }
               topLevelComponentInstance.applyRenderContext((), renderContext, snapshot)
               renderContext.finalizeDocument()
               timers.prepareRender()
             }
        _ <- if (frontend.recoversView) {
               val produced = snapshot[S](Id.TopLevel).getOrElse(initialState)
               val handlers = topLevelComponentInstance.allEventHandlers.toMap
               frontend.resetDomChangesAuthorized(
                 renderContext.diff,
                 outputAuthorization(produced),
                 () => { publishedEventHandlers.set(handlers); acceptRender() }
               )
             } else {
               // A view that resumes publishes this render as revision 0.
               val handlers = if (frontend.resuming) topLevelComponentInstance.allEventHandlers.toMap
                 else Map.empty[EventId, Vector[DomEventMessage => F[Boolean]]]
               frontend.acceptInitialRender(() => publish(handlers))
             }
        _ <- Effect[F].delay { timers.flush(); topLevelComponentInstance.dropObsoleteMisc() }
        _ <- saveRenderContextIfNecessary()
      } yield ()

    def start(): F[Unit] = if (renderFiles.exists(_.saved)) {

      // Initialize with
      // 1. Old page in users browser
      // 2. Has saved render context
      for {
        _ <- frontend.resetEventCounters()
        _ <- reloadCssIfNecessary()
        _ <- Effect[F].delay {
               renderContext.swap()
               renderContext.reset()
             }
        // The page shows a render of older code. For a view that resumes that
        // display is revision 0, and no handler of it is known.
        _ <- if (frontend.resuming) frontend.acceptInitialRender(() => publishedEventHandlers.set(Map.empty))
             else Effect[F].unit
        // Serialized render context exists.
        // It means that user is looking at page
        // generated by old code. The code may
        // consist changes in render, so we
        // should deliver them to the user.
        _ <- render()
        // Start handlers (same as the "pre-rendered page" init path).
        _ <- frontend.browserHistoryMessages
               .foreach(onHistory)
               .start
        _ <- frontend.domEventMessages
               .foreach(onEvent)
               .start
        _ <- if (delayedRender.toMillis > 0) {
               internalStateStream
                 .buffer(delayedRender)
                 .foreach { xs =>
                   onState(xs.flatMap(_._3)).recover { case error =>
                     reportInteractionFailure("Unable to process buffered state update", error)
                     ()
                   }
                 }
                 .start
             } else {
               internalStateStream.foreach { x =>
                 onState(x._3.toSeq).recover { case error =>
                   reportInteractionFailure("Unable to process state update", error)
                   ()
                 }
               }.start
             }
        _ <- topLevelComponentInstance.initialize()
        _ <- startTimersWhenReady()
      } yield ()

    } else {

      // Initialize with pre-rendered page
      for {
        _ <- frontend.resetEventCounters()
        _ <- reloadCssIfNecessary()
        _ <- renderInitialState()
        // Start handlers
        _ <- frontend.browserHistoryMessages
               .foreach(onHistory)
               .start
        _ <- frontend.domEventMessages
               .foreach(onEvent)
               .start
        _ <- if (delayedRender.toMillis > 0) {
               internalStateStream
                 .buffer(delayedRender)
                 .foreach { xs =>
                   onState(xs.flatMap(_._3)).recover { case error =>
                     reportInteractionFailure("Unable to process buffered state update", error)
                     ()
                   }
                 }
                 .start
             } else {
               internalStateStream.foreach { x =>
                 onState(x._3.toSeq).recover { case error =>
                   reportInteractionFailure("Unable to process state update", error)
                   ()
                 }
               }.start
             }
        // Init component
        _ <- topLevelComponentInstance.initialize()
        _ <- startTimersWhenReady()
      } yield ()
    }
    frontend.authorizeInteraction().flatMap(_ => Effect[F].delayAsync { ensureActive(); start() }).recoverF { case error =>
      abortRender()
      Effect[F].fail(error)
    }
  }
}

object ApplicationInstance {

  /**
   * Receives what an application instance announces to its extensions.
   *
   * Both methods are called on the thread that writes or publishes. They must
   * be quick and must not throw.
   */
  private[spoonbill] trait Observer[-S, -M] {

    /** A write of the top-level state, in the order the instance announces writes. */
    def state(value: S): Unit

    /** A message published on the top level, in publish order. */
    def message(value: M): Unit
  }
}
