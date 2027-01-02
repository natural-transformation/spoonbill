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
    case Chunked, Staged, Switched
  }
  final case class Plan(body: Body, last: Boolean)

  def closes(headers: Seq[(String, String)]): Boolean =
    headers.exists { case (name, value) =>
      Headers.Connection.equalsIgnoreCase(name) && value != null && value.split(',').exists(_.trim.equalsIgnoreCase("close"))
    }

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
      case Some(0L) => Plan(Body.Suppress(Some(0L)), last)
      case Some(n) => Plan(Body.Fixed(n), last)
      case None if version == Version.Http10 => Plan(Body.Staged, last = true)
      case None => Plan(Body.Chunked, last)
    }
  }

  // This cell owns output, not byte accounting. ExactLength protects
  // fixed responses and Http10Response stages unsized HTTP/1.0 bodies.
  enum Stage {
    case Header(body: Body)
    case Raw, Chunked, Discard, Released
  }
  enum Step { case SendHeader, Pull, Cancel, End }
  enum Value { case Send, Chunk, Drop }
  enum Eof { case End, LastChunk }

  def next(stage: Stage): (Stage, Step) = stage match {
    case Stage.Header(body) =>
      val content = body match {
        case Body.Suppress(_) => Stage.Discard
        case Body.Chunked => Stage.Chunked
        case Body.Fixed(_) | Body.Switched | Body.Staged => Stage.Raw
      }
      (content, Step.SendHeader)
    // Only the masked cancellation operation may claim the release.
    case Stage.Discard => (Stage.Discard, Step.Cancel)
    case Stage.Released => (stage, Step.End)
    case _              => (stage, Step.Pull)
  }

  def received(stage: Stage, size: Long): (Stage, Value) = stage match {
    case Stage.Chunked if size > 0 => (stage, Value.Chunk)
    case Stage.Chunked | Stage.Raw => (stage, Value.Send)
    case _ => (stage, Value.Drop)
  }

  def eof(stage: Stage): (Stage, Eof) = stage match {
    case Stage.Chunked => (Stage.Released, Eof.LastChunk)
    case Stage.Raw => (Stage.Released, Eof.End)
    case _ => (stage, Eof.End)
  }

  def release(stage: Stage): (Stage, Boolean) = (Stage.Released, stage != Stage.Released)
}
