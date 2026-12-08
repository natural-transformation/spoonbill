package spoonbill.server

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{ExecutionContext, Future}
import spoonbill.effect.Effect

final class SpoonbillServiceConfigSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.global
  private given Effect[Future]   = Effect.futureEffect

  private val stateLoader = StateLoader.default[Future, String]("state")

  private def configured(limit: Option[Int]) =
    SpoonbillServiceConfig[Future, String, Any](stateLoader = stateLoader, heartbeatLimit = limit)

  "The heartbeat limit" should "be 2 by default" in {
    SpoonbillServiceConfig[Future, String, Any](stateLoader).heartbeatLimit shouldBe Some(2)
  }

  it should "refuse a limit below 2: with 1 a page reloads before it sends a heartbeat, and 0 or less is no limit" in {
    // With 1 the page reaches the limit at its first interval. With 0 or less
    // the page had no limit while the server still answered its heartbeats.
    Vector(1, 0, -1, Int.MinValue).foreach { limit =>
      val refused = intercept[IllegalArgumentException](configured(Some(limit)))
      refused.getMessage should include("heartbeatLimit must be None or at least 2")
    }
  }

  it should "refuse such a limit through copy as well" in {
    // Built outside the check, so that only `copy` can throw.
    val unlimited = configured(None)
    val refused   = intercept[IllegalArgumentException](unlimited.copy(heartbeatLimit = Some(1)))
    refused.getMessage should include("heartbeatLimit must be None or at least 2")
  }

  it should "accept 2 or more, and None for no limit" in {
    Vector(Some(2), Some(3), Some(120), Some(Int.MaxValue), None).foreach { limit =>
      configured(limit).heartbeatLimit shouldBe limit
    }
  }
}
