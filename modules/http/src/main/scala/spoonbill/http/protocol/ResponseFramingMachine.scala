package spoonbill.http.protocol

import spoonbill.web.{Headers, Request}

/** Choose the response boundary and whether HTTP may parse another request.
  * The stream interpreter owns source pulls, byte encoding and cancellation.
  */
private[http] object ResponseFramingMachine {
  enum Version(val wire: String) {
    case Http10 extends Version("HTTP/1.0")
    case Http11 extends Version("HTTP/1.1")
  }

  enum Body {
    case Suppress(representationLength: Option[Long])
    case Fixed(length: Long)
    case Chunked, UntilClose, Switched
  }
  final case class Plan(body: Body, last: Boolean)

  def closes(headers: Seq[(String, String)]): Boolean =
    headers.exists { case (name, value) =>
      Headers.Connection.equalsIgnoreCase(name) && value != null && value.split(',').exists(_.trim.equalsIgnoreCase("close"))
    }

  def interim(code: Int): Boolean = code >= 100 && code < 200 && code != 101

  // RFC 9112 sections 6.1, 6.3 and 9.3. We do not negotiate HTTP/1.0 persistence.
  def plan(version: Version, method: Request.Method, code: Int, length: Option[Long], close: Boolean): Plan = {
    require(length.forall(_ >= 0), "Negative response length")
    val last = close || version == Version.Http10
    if (code == 101 || (method == Request.Method.Connect && code >= 200 && code < 300))
      Plan(Body.Switched, last = true)
    else if (code < 200 || code == 204) Plan(Body.Suppress(None), last)
    else if (code == 205) Plan(Body.Suppress(Some(0L)), last)
    else if (method == Request.Method.Head || code == 304) Plan(Body.Suppress(length), last)
    else length match {
      case Some(n) => Plan(Body.Fixed(n), last)
      case None if version == Version.Http10 => Plan(Body.UntilClose, last = true)
      case None => Plan(Body.Chunked, last)
    }
  }

  // There is one sequential writer. Cancellation can race with a pending pull.
  // A value that is too long still delivers the declared bytes. The next step
  // refuses the rest and leaves the source for abort to cancel.
  enum Stage {
    case Header(body: Body)
    case Fixed(remaining: Long)
    case Raw, Chunked, Surplus, Discard, Released
  }
  enum Step { case SendHeader, Pull, Refuse, Cancel, End }
  enum Value {
    case Send, Chunk, Drop
    case Cut(length: Long)
  }
  enum Eof { case End, LastChunk, Incomplete }

  def next(stage: Stage): (Stage, Step) = stage match {
    case Stage.Header(body) =>
      val content = body match {
        case Body.Fixed(n) => Stage.Fixed(n)
        case Body.Suppress(_) => Stage.Discard
        case Body.Chunked => Stage.Chunked
        case Body.UntilClose | Body.Switched => Stage.Raw
      }
      (content, Step.SendHeader)
    case Stage.Surplus => (Stage.Discard, Step.Refuse)
    case Stage.Discard => (Stage.Released, Step.Cancel)
    case Stage.Released => (stage, Step.End)
    case _              => (stage, Step.Pull)
  }

  def received(stage: Stage, size: Long): (Stage, Value) = stage match {
    case Stage.Fixed(left) if size > left => (Stage.Surplus, Value.Cut(left))
    case Stage.Fixed(left) => (Stage.Fixed(left - size), Value.Send)
    case Stage.Chunked if size > 0 => (stage, Value.Chunk)
    case Stage.Chunked | Stage.Raw => (stage, Value.Send)
    case _ => (stage, Value.Drop)
  }

  def eof(stage: Stage): (Stage, Eof) = stage match {
    case Stage.Fixed(left) if left > 0 => (Stage.Released, Eof.Incomplete)
    case Stage.Chunked => (Stage.Released, Eof.LastChunk)
    case Stage.Fixed(_) | Stage.Raw => (Stage.Released, Eof.End)
    case _ => (stage, Eof.End)
  }

  def release(stage: Stage): (Stage, Boolean) = (Stage.Released, stage != Stage.Released)
}
