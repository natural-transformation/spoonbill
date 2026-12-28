package spoonbill.http.protocol

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.web.Request.Method
import ResponseFramingMachine.*
import ResponseFramingMachine.Version.*

final class ResponseFramingMachineSpec extends AnyFlatSpec with Matchers {
  "HTTP response framing" should "choose exactly one boundary and retire the connection when required" in {
    for (version <- Version.values; close <- List(false, true)) {
      val last = close || version == Http10
      def choose(code: Int, method: Method = Method.Get, length: Option[Long] = Some(8L)): Plan =
        plan(version, method, code, length, close)

      choose(200) shouldBe Plan(Body.Fixed(8L), last)
      choose(200, length = None) shouldBe Plan(if (version == Http10) Body.UntilClose else Body.Chunked, last)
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
      Body.UntilClose -> Stage.Raw,
      Body.Switched -> Stage.Raw,
      Body.Fixed(8L) -> Stage.Fixed(8L),
      Body.Suppress(Some(8L)) -> Stage.Discard,
      Body.Suppress(None) -> Stage.Discard
    )
    for ((body, content) <- starts) {
      val header = Stage.Header(body)
      next(header) shouldBe (content, Step.SendHeader)
      next(content) shouldBe (
        if (content == Stage.Discard) (Stage.Released, Step.Cancel) else (content, Step.Pull)
      )
      release(header) shouldBe (Stage.Released, true)
      release(content) shouldBe (Stage.Released, true)
    }
    next(Stage.Released) shouldBe (Stage.Released, Step.End)
    release(Stage.Released) shouldBe (Stage.Released, false)
    received(Stage.Released, 1) shouldBe (Stage.Released, Value.Drop)
    eof(Stage.Released) shouldBe (Stage.Released, Eof.End)
  }

  it should "count fixed bytes without overflow and cut a value at the declared length" in {
    val framing = plan(Http11, Method.Get, 200, Some(Long.MaxValue), close = false)
    val (first, _) = next(Stage.Header(framing.body))
    val (last, accepted) = received(first, Long.MaxValue - 1)
    accepted shouldBe Value.Send
    last shouldBe Stage.Fixed(1L)
    received(last, 0) shouldBe (last, Value.Send)
    eof(last) shouldBe (Stage.Released, Eof.Incomplete)
    received(last, 2) shouldBe (Stage.Surplus, Value.Cut(1L))
    release(Stage.Surplus) shouldBe (Stage.Released, true)
    next(Stage.Surplus) shouldBe (Stage.Discard, Step.Refuse)
    release(Stage.Discard) shouldBe (Stage.Released, true)
    val (complete, send) = received(last, 1)
    send shouldBe Value.Send
    complete shouldBe Stage.Fixed(0L)
    eof(complete) shouldBe (Stage.Released, Eof.End)
    received(complete, 1) shouldBe (Stage.Surplus, Value.Cut(0L))
  }

  it should "issue the last chunk only on normal EOF" in {
    received(Stage.Chunked, 0) shouldBe (Stage.Chunked, Value.Send)
    received(Stage.Chunked, 1) shouldBe (Stage.Chunked, Value.Chunk)
    eof(Stage.Chunked) shouldBe (Stage.Released, Eof.LastChunk)
    eof(Stage.Released) shouldBe (Stage.Released, Eof.End)
  }
}
