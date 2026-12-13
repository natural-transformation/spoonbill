package spoonbill.server.internal.services

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.cats.IO3Effect
import spoonbill.core.security.{DeviceId, SessionId}
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.effect.{Effect, Queue}
import spoonbill.server.{
  ApplicationStateInitialization,
  SessionAccessControl,
  SessionAccessDenied,
  SessionGuard,
  SessionMode,
  SpoonbillServiceConfig,
  StateLoader
}
import spoonbill.state.{StateManager, StateStorage}
import spoonbill.state.javaSerialization.*
import spoonbill.web.{PathAndQuery, Request}

final class GuardedRestoreCancellationSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.global
  private val page    = Qsid.of("device", "retired")
  private val another = Qsid.of("device", "another")
  private val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())

  private def sessions(
    initialization: ApplicationStateInitialization[IO],
    own: Option[StateStorage.DefaultStateStorage[IO, String]] = None,
    supplied: Option[StateStorage[IO, String]] = None
  )(using Effect[IO]) = {
    val control = new SessionAccessControl[IO, String] {
      def authorizeHttp(request: Request.Head, state: String): IO[Unit] = IO.unit
      def open(qsid: Qsid, request: Request.Head, connection: ConnectionId): IO[SessionGuard[IO, String]] =
        IO.pure(new SessionGuard[IO, String] {
          val applicationStateInitialization = initialization
          def authorize(state: String): IO[Unit]   = IO.unit
          def connected(state: String): IO[String] = IO.pure(state)
          def close(): IO[Unit]                    = IO.unit
        })
    }
    val config = SpoonbillServiceConfig[IO, String, Unit](
      stateLoader = StateLoader.default("fresh"),
      sessionMode = SessionMode.CustomGuard(control, bootstrapStorage = supplied)
    )
    new SessionsService(config, new PageService(config), ownStorage = own)
  }

  "An unevaluated local read" should "leave the retired manager in the bounded cache" in {
    given Effect[IO] = new IO3Effect(global)
    val storage = StateStorage.ephemeral[IO, String](1)
    val checked = for {
      _     <- storage.create(page.deviceId, page.sessionId, "saved")
      _     <- IO(storage.remove(page.deviceId, page.sessionId))
      read   = storage.get(page.deviceId, page.sessionId)
      kept  <- storage.exists(page.deviceId, page.sessionId)
      _     <- storage.create(another.deviceId, another.sessionId, "other")
      _     <- IO(storage.remove(another.deviceId, another.sessionId))
      result <- read.attempt
    } yield {
      kept shouldBe true
      result.left.toOption.get shouldBe a[NoSuchElementException]
    }
    checked.timeout(5.seconds).unsafeRunSync()
  }

  "A retained restore" should "reject a promotion queued before cancellation but run after cleanup" in {
    val restoring = new AtomicReference[IO[Boolean]]()
    val queued    = new AtomicReference[IO[Unit]]()
    given Effect[IO] = new IO3Effect(global) {
      override def flatMap[A, B](task: IO[A])(next: A => IO[B]): IO[B] =
        if (task ne restoring.get()) super.flatMap(task)(next)
        else task.flatMap { exists =>
          // Model a runtime where teardown can finish ahead of dispatched work.
          // Keep the actual continuation and cancel through the attach's guarantee.
          val promotion = next(exists)
          IO(queued.set(promotion.void)) *> IO.canceled *> IO.never[B]
        }
    }
    val storage = new StateStorage.DefaultStateStorage[IO, String](1, allowDevMode = false) {
      private val checks = new AtomicInteger()
      override def exists(device: DeviceId, session: SessionId): IO[Boolean] = {
        val result = super.exists(device, session)
        // The first lookup selects open or resume. The second precedes promotion.
        if (checks.incrementAndGet() == 2) restoring.set(result)
        result
      }
    }
    val service = sessions(ApplicationStateInitialization.Retained[IO](), own = Some(storage))
    val checked = for {
      _       <- storage.create(page.deviceId, page.sessionId, "saved")
      _       <- IO(storage.remove(page.deviceId, page.sessionId))
      attach  <- service.createAppIfNeeded(page, request, Queue[IO, String]().stream).start
      outcome <- attach.join
      late    <- IO.defer(queued.get()).attempt
      kept    <- storage.exists(page.deviceId, page.sessionId)
      _       <- storage.create(another.deviceId, another.sessionId, "other")
      _       <- IO(storage.remove(another.deviceId, another.sessionId))
      present <- storage.exists(page.deviceId, page.sessionId)
    } yield {
      outcome.isCanceled shouldBe true
      kept shouldBe true
      present shouldBe false
      late.left.toOption.get shouldBe a[SessionAccessDenied]
    }
    checked.timeout(5.seconds).unsafeRunSync()
  }

  for ((mode, initialization) <- List(
    "retained"      -> ApplicationStateInitialization.Retained[IO](),
    "reconstructed" -> ApplicationStateInitialization.Reconstructed[IO](() => IO.unit)
  )) {
    s"A $mode guarded restore" should "return a promoted state to the bounded cache on cancellation" in {
      // Interrupt the real promotion as soon as its synchronous step returns,
      // before the attaching fiber can use the manager in a continuation.
      given Effect[IO] = new IO3Effect(global) {
        override def delay[A](value: => A): IO[A] = super.delay(value).flatTap {
          case _: StateManager[?] => IO.canceled
          case _                  => IO.unit
        }
      }
      val storage = new StateStorage.DefaultStateStorage[IO, String](1, allowDevMode = false)
      val service = sessions(initialization, own = Some(storage))
      val checked = for {
        _       <- storage.create(page.deviceId, page.sessionId, "saved")
        _       <- IO(storage.remove(page.deviceId, page.sessionId))
        attach  <- service.createAppIfNeeded(page, request, Queue[IO, String]().stream).start
        outcome <- attach.join
        view    <- service.getApp(page)
        kept    <- storage.exists(page.deviceId, page.sessionId)
        // Retiring a second state evicts the first only if it is no longer live.
        _       <- storage.create(another.deviceId, another.sessionId, "other")
        _       <- IO(storage.remove(another.deviceId, another.sessionId))
        present <- storage.exists(page.deviceId, page.sessionId)
      } yield {
        outcome.isCanceled shouldBe true
        view shouldBe None
        kept shouldBe true
        present shouldBe false
      }
      checked.timeout(5.seconds).unsafeRunSync()
    }

    it should "preserve a repository row when loading its snapshot fails" in {
      given Effect[IO] = new IO3Effect(global)
      val failure = new IllegalStateException("Snapshot unavailable")
      val checked = for {
        row <- Ref.of[IO, Boolean](true)
        storage = StateStorage.fromRepository[IO, String](
          repositoryExists = _ => row.get,
          loadSnapshot = _ => IO.raiseError(failure),
          createSnapshot = (_, _) => IO.unit,
          writeNode = (_, _, _) => IO.unit,
          deleteNode = (_, _) => IO.unit,
          removeRepository = _ => row.set(false)
        )
        service = sessions(initialization, supplied = Some(storage))
        result <- service.createAppIfNeeded(page, request, Queue[IO, String]().stream).attempt
        // This lookup also waits for any deletion started by teardown.
        present <- storage.exists(page.deviceId, page.sessionId)
      } yield {
        result shouldBe Left(failure)
        present shouldBe true
      }
      checked.timeout(5.seconds).unsafeRunSync()
    }
  }
}
