package spoonbill.zio.http

import spoonbill.data.Bytes
import spoonbill.effect.{Reporter, Stream}
import spoonbill.zio.ZioFailure
import zio.{Ref, RIO, UIO, URIO, ZIO}
import zio.http.Body
import zio.http.netty.server.ServerResponseScope
import zio.stream.ZStream

/** A live server request may withdraw an unread response. The first body
  * consumer takes the right to release it, unless withdrawal won first.
  */
private[http] final class ResponseSource[R](source: Stream[RIO[R, *], Bytes], reporter: Reporter) {
  private def report(error: Throwable): UIO[Unit] =
    ZIO.attempt(reporter.error("ZIO HTTP response failed", error)).ignore

  /** With no body to start, cleanup is part of constructing the response. */
  def discard: RIO[R, Unit] =
    ZIO.suspend(source.cancel()).tapErrorCause { cause =>
      report(ZioFailure.primary(cause)(identity).getOrElse(cause.squash))
    }.mapError(cause => new java.io.IOException("HTTP response cleanup failed", cause))

  private def abort(primary: Option[Throwable]): URIO[R, Unit] =
    ZIO.suspend(source.cancel()).catchAllCause { cause =>
      val error = ZioFailure.primary(cause)(identity).getOrElse(cause.squash)
      if (primary.exists(_ eq error)) ZIO.unit else report(error)
    }

  def invalid(error: Throwable): URIO[R, Unit] = report(error) *> abort(Some(error))

  def body(length: Option[Long], request: Option[ServerResponseScope]): RIO[R, Body] = ZIO.environmentWithZIO[R] { env =>
    import ResponseSource.Ownership.*
    for {
      owner <- Ref.make[ResponseSource.Ownership](Offered(abort(None).provideEnvironment(env)))
      withdraw = owner.modify(_.withdraw).flatten
      _ <- ZIO.foreachDiscard(request)(_.onEnd(withdraw))
      stream = ZStream.unwrapScoped[R] {
        val claim = owner.modify(_.claim).flatMap {
          case true  => ZIO.unit
          case false => ZIO.fail(new IllegalStateException("Response body already claimed or canceled"))
        }
        ZIO.acquireReleaseExit(claim) { (_, exit) =>
          // A successful take or runHead can finish without ever pulling EOF.
          owner.getAndSet(Detached).flatMap {
            case Reading =>
              val primary = exit.causeOption.flatMap { cause =>
                cause.failureOption.collect { case t: Throwable => t }.orElse(cause.dieOption)
              }
              // A failed writer must unwind before Netty can close the
              // transport. Page cleanup can itself wait for that close.
              // Keep the release in the driver's accounting, even if this
              // handler outlived its original request.
              request match {
                case Some(scope) if exit.isFailure => scope.onEndOrNow(abort(primary).provideEnvironment(env))
                case _ => abort(primary)
              }
            case _ => ZIO.unit
          }
        }.as(ResponseBoundary.bytes(source, length, owner.set(Detached), report))
      }
      result <- length match {
        case Some(n) => Body.fromStreamEnv(stream, n)
        case None    => Body.fromStreamChunkedEnv(stream)
      }
    } yield result
  }
}

private[http] object ResponseSource {
  private enum Ownership {
    case Offered(cancel: UIO[Unit])
    // Detached means no further cancel is owed by this owner. An already
    // claimed finalizer can still be running.
    case Reading, Detached

    def claim: (Boolean, Ownership) = this match {
      case Offered(_) => (true, Reading)
      case _          => (false, this)
    }

    def withdraw: (UIO[Unit], Ownership) = this match {
      case Offered(cancel) => (cancel, Detached)
      case _               => (ZIO.unit, this)
    }
  }
}
