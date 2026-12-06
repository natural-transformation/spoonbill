package spoonbill.auth

import spoonbill.core.auth.{BrowserCapacityResource, BrowserCapacityWarning, BrowserConfiguration}
import spoonbill.effect.{Effect, Reporter}
import spoonbill.effect.syntax.*

/** Warning transition memory, invoked only at the coordinator's existing observation points. */
private[auth] final class BrowserCapacityObserver[F[_], P](
  persistence: BrowserPersistence[F, P],
  configuration: BrowserConfiguration,
  onCapacityWarning: BrowserCapacityWarning => Unit,
  reporter: Reporter
)(using F: Effect[F]) {
  private var warned = Map.empty[BrowserCapacityResource, Boolean]

  def observe(): F[Unit] = persistence.capacity.flatMap {
    case Right(Some(usage)) => F.delay {
      val warnings = usage.warnings(configuration.capacityWarningPercent)
      warnings.foreach { warning =>
        if (!warned.get(warning.resource).contains(warning.exhausted)) {
          reporter.warning(s"Browser capacity ${warning.resource}: ${warning.used}/${warning.limit}; exhausted=${warning.exhausted}")
          onCapacityWarning(warning)
        }
      }
      warned = warnings.map(value => value.resource -> value.exhausted).toMap
    }
    case Right(None) => F.unit
    case Left(_) => F.delay(reporter.warning("Browser capacity observation unavailable"))
  }.recover { case scala.util.control.NonFatal(error) => reporter.error("Browser capacity observer failed", error) }

}
