package spoonbill.zio.http

import spoonbill.data.Bytes
import spoonbill.effect.{Reporter, Stream}
import spoonbill.zio.ZioFailure
import spoonbill.zio.streams.*
import zio.{Exit, Ref, RIO, Scope, UIO, URIO, ZIO}
import zio.http.Body
import zio.stream.ZStream

/** A returned response initially belongs to the request. The first body
  * consumer takes the right to release it, unless request failure won first.
  */
private[http] final class ResponseSource[R](source: Stream[RIO[R, *], Bytes], reporter: Reporter) {
  private def report(error: Throwable): UIO[Unit] =
    ZIO.attempt(reporter.error("ZIO HTTP response failed", error)).ignore

  /** With no body to start, cleanup is part of constructing the response. */
  def discard: RIO[R, Unit] =
    ZIO.suspend(source.cancel()).tapErrorCause { cause =>
      report(ZioFailure.primary(cause)(identity).getOrElse(cause.squash))
    }

  private def abort(primary: Option[Throwable]): URIO[R, Unit] =
    ZIO.suspend(source.cancel()).catchAllCause { cause =>
      val error = ZioFailure.primary(cause)(identity).getOrElse(cause.squash)
      if (primary.exists(_ eq error)) ZIO.unit else report(error)
    }

  def invalid(error: Throwable): URIO[R, Unit] = report(error) *> abort(Some(error))

  private def finish(exit: Exit[Any, Any]): URIO[R, Unit] = exit match {
    case Exit.Success(_) => ZIO.unit
    case Exit.Failure(cause) =>
      val primary = cause.failureOption.collect { case t: Throwable => t }.orElse(cause.dieOption)
      primary match {
        case Some(error: ResponseBoundary.ShortBody)   => report(error) // EOF already closed the source.
        case Some(error: ResponseBoundary.SurplusBody) => invalid(error)
        case _                                        => abort(primary)
      }
  }

  def body(length: Option[Long]): RIO[R, Body] = ZIO.environmentWithZIO[R] { env =>
    val bytes = length match {
      case Some(n) => ResponseBoundary.fixed(source, n)
      case None    => source.toZStream.flatMap(value => ZStream.fromIterable(value.as[Array[Byte]]))
    }
    // A request can contain more than one response. Its failure says
    // nothing about whether this particular source has reached EOF.
    val withdraw = abort(None).provideEnvironment(env)
    for {
      // The finalizer retains only this cell once the consumer has taken the release.
      pending <- Ref.make(Option(withdraw))
      // ZIO HTTP's Netty driver wraps both routing and the write in one scope.
      // Direct callers can return the response from a successful scope and
      // read it later. Explicit environment replacement can omit the scope.
      _ <- ZIO.foreachDiscard(env.getDynamic[Scope]) { request =>
        request.addFinalizerExit {
          case Exit.Failure(_) => pending.getAndSet(None).flatMap(cleanup => ZIO.foreachDiscard(cleanup)(identity))
          case _ => ZIO.unit
        }
      }
      stream = ZStream.unwrapScoped[R] {
        val claim = pending.getAndSet(None).someOrFail(new IllegalStateException("Response body already claimed or canceled"))
        ZIO.acquireReleaseExit(claim.unit)((_, exit) => finish(exit)).as(bytes)
      }
      result <- length match {
        case Some(n) => Body.fromStreamEnv(stream, n)
        case None    => Body.fromStreamChunkedEnv(stream)
      }
    } yield result
  }
}
