package sessionconsumer

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.compiletime.testing.typeChecks

/** Exercise the service configuration API from an application's package. */
final class SessionModeBoundarySpec extends AnyFlatSpec with Matchers {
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
