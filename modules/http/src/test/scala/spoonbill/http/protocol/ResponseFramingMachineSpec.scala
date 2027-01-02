package spoonbill.http.protocol

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.web.Request.Method
import spoonbill.effect.io.ExactLength
import ResponseFramingMachine.*
import ResponseFramingMachine.Version.*

final class ResponseFramingMachineSpec extends AnyFlatSpec with Matchers {
  "HTTP response framing" should "choose exactly one boundary and retire the connection when required" in {
    for (version <- Version.values; close <- List(false, true)) {
      val last = close || version == Http10
      def choose(code: Int, method: Method = Method.Get, length: Option[Long] = Some(8L)): Plan =
        plan(version, method, code, length, close)

      choose(200, length = Some(0L)) shouldBe Plan(Body.Suppress(Some(0L)), last)
      choose(200) shouldBe Plan(Body.Fixed(8L), last)
      choose(200, length = None) shouldBe Plan(if (version == Http10) Body.Staged else Body.Chunked, last)
      choose(200, Method.Head) shouldBe Plan(Body.Suppress(Some(8L)), last)
      choose(304) shouldBe Plan(Body.Suppress(Some(8L)), last)
      for (code <- List(100, 103, 199, 204)) choose(code) shouldBe Plan(Body.Suppress(None), last)
      choose(205) shouldBe Plan(Body.Suppress(Some(0L)), last)
      choose(101) shouldBe Plan(Body.Switched, last = true)
      choose(200, Method.Connect) shouldBe Plan(Body.Switched, last = true)
      choose(407, Method.Connect) shouldBe Plan(Body.Fixed(8L), last)
    }
  }

  it should "keep the release claim unique before, during and after delivery" in {
    val starts = List(
      Body.Chunked -> Stage.Chunked,
      Body.Staged -> Stage.Raw,
      Body.Switched -> Stage.Raw,
      Body.Fixed(8L) -> Stage.Raw,
      Body.Suppress(Some(8L)) -> Stage.Discard,
      Body.Suppress(None) -> Stage.Discard
    )
    for ((body, content) <- starts) {
      val header = Stage.Header(body)
      next(header) shouldBe (content, Step.SendHeader)
      next(content) shouldBe (
        if (content == Stage.Discard) (Stage.Discard, Step.Cancel) else (content, Step.Pull)
      )
      release(header) shouldBe (Stage.Released, true)
      release(content) shouldBe (Stage.Released, true)
    }
    next(Stage.Released) shouldBe (Stage.Released, Step.End)
    release(Stage.Released) shouldBe (Stage.Released, false)
    received(Stage.Released, 1) shouldBe (Stage.Released, Value.Drop)
    eof(Stage.Released) shouldBe (Stage.Released, Eof.End)
  }

  it should "require EOF after exactly the declared number of bytes, even near Long.MaxValue" in {
    import ExactLength.{Position, Step as Action}
    def fixed(position: Position[Long], size: Option[Long]) = ExactLength.fixed(position, size)(identity)
    val start = Position.Reading(Long.MaxValue)
    fixed(start, Some(Long.MaxValue - 1)) shouldBe Action.Emit(Long.MaxValue - 1, 1L)
    val last = Position.Reading(1L)
    fixed(last, Some(0)) shouldBe Action.Skip
    fixed(last, None) shouldBe Action.Short
    fixed(last, Some(2)) shouldBe Action.Surplus
    fixed(last, Some(1)) shouldBe Action.Hold(1L)
    val checking = Position.Checking(1L)
    fixed(checking, Some(0)) shouldBe Action.Skip
    fixed(checking, None) shouldBe Action.Complete(1L)
    fixed(checking, Some(1)) shouldBe Action.Surplus
  }

  it should "issue the last chunk only on normal EOF" in {
    received(Stage.Chunked, 0) shouldBe (Stage.Chunked, Value.Send)
    received(Stage.Chunked, 1) shouldBe (Stage.Chunked, Value.Chunk)
    eof(Stage.Chunked) shouldBe (Stage.Released, Eof.LastChunk)
    eof(Stage.Released) shouldBe (Stage.Released, Eof.End)
  }
}
