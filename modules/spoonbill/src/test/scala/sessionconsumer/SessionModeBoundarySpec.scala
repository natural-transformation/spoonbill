package sessionconsumer

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.compiletime.testing.typeChecks

/** Exercise the service configuration API from an application's package. */
final class SessionModeBoundarySpec extends AnyFlatSpec with Matchers {
  "Page ownership" should "reject key-only implementations, builders and session overrides at compile time" in {
    typeChecks("""
      import scala.concurrent.Future
      abstract class OldStorage extends spoonbill.state.StateStorage[Future, Int]
    """) shouldBe false
    typeChecks("""
      import scala.concurrent.Future
      import spoonbill.state.javaSerialization.*
      val builder = spoonbill.state.StateStorage.fromRepository[Future, Int] _
    """) shouldBe false
    typeChecks("""
      import spoonbill.server.SessionMode
      def legacy[F[_], S] = SessionMode.Legacy[F, S](None)
    """) shouldBe false
    typeChecks("""
      import spoonbill.server.SessionMode
      def legacy[F[_], S](mode: SessionMode.Legacy[F, S]) = mode.copy(storage = None)
    """) shouldBe false
    typeChecks("""
      import spoonbill.server.*
      def custom[F[_], S](guard: SessionAccessControl[F, S]) = SessionMode.CustomGuard(guard, None, None)
    """) shouldBe false
    typeChecks("""
      import spoonbill.server.SessionMode
      def custom[F[_], S](mode: SessionMode.CustomGuard[F, S]) = mode.copy(bootstrapStorage = None)
    """) shouldBe false
  }

  "A browser security bundle" should "let the application select browser authentication as one unit" in {
    typeChecks("""
      import spoonbill.auth.BrowserAuthentication
      import spoonbill.server.*
      def configure[F[_], S, P, M](browser: BrowserAuthentication[F, S, P], config: SpoonbillServiceConfig[F, S, M]) =
        config.copy(sessionMode = SessionMode.BrowserAuth(browser.bundle()))(config.executionContext)
    """) shouldBe true
  }

  it should "keep issuance and individual components private to the framework" in {
    typeChecks("""
      import spoonbill.auth.*
      def issue[F[_], S, P](browser: BrowserAuthentication[F, S, P]) = new BrowserSecurityBundle[F, S](browser)
    """) shouldBe false
    typeChecks("""
      def access[F[_], S](bundle: spoonbill.auth.BrowserSecurityBundle[F, S]) = bundle.access
    """) shouldBe false
    typeChecks("""
      def completion[F[_], S](bundle: spoonbill.auth.BrowserSecurityBundle[F, S]) = bundle.completion
    """) shouldBe false
    typeChecks("""
      def store[F[_], S](bundle: spoonbill.auth.BrowserSecurityBundle[F, S]) = bundle.presentationStore
    """) shouldBe false
  }
}
