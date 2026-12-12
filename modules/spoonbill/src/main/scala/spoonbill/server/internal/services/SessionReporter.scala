package spoonbill.server.internal.services

import scala.util.control.NonFatal
import spoonbill.effect.Reporter

/**
 * A failed diagnostic must not stop an idle watch or interrupt a one-shot
 * cleanup. Guard only the reporter call, leaving session work and callbacks
 * outside the catch. Reporting the failure again could recurse.
 */
private[services] final class SessionReporter private (delegate: Reporter) extends Reporter {
  private inline def report(inline send: Unit): Unit =
    try send
    catch { case NonFatal(_) => () }

  def error(message: String, cause: Throwable): Unit   = report(delegate.error(message, cause))
  def error(message: String): Unit                     = report(delegate.error(message))
  def warning(message: String, cause: Throwable): Unit = report(delegate.warning(message, cause))
  def warning(message: String): Unit                   = report(delegate.warning(message))
  def info(message: String): Unit                      = report(delegate.info(message))
  def debug(message: String): Unit                     = report(delegate.debug(message))
  def debug(message: String, arg1: Any): Unit          = report(delegate.debug(message, arg1))
  def debug(message: String, arg1: Any, arg2: Any): Unit =
    report(delegate.debug(message, arg1, arg2))
  def debug(message: String, arg1: Any, arg2: Any, arg3: Any): Unit =
    report(delegate.debug(message, arg1, arg2, arg3))
}

private[services] object SessionReporter {
  def apply(reporter: Reporter): SessionReporter = reporter match {
    case session: SessionReporter => session
    case other                    => new SessionReporter(other)
  }
}
