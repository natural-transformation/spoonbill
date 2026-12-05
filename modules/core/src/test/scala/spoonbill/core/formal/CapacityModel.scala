package spoonbill.core.formal

import Codec.*
import spoonbill.core.auth.*

/**
 * The limits, the retention policy, the capacity warnings and the checked
 * records against their models.
 */
private[formal] object CapacityModel {
  private def show(warnings: Vector[BrowserCapacityWarning]): String =
    warnings.map(warning => s"${warning.resource}:${warning.used}:${warning.limit}:${warning.exhausted}").mkString(",")

  /** The seven counts that have a limit, in the order of the table's cells. */
  private def usage(counts: Vector[Long], limits: BrowserPersistenceLimits): BrowserPersistenceUsage = {
    if (counts.size != 7) sys.error(s"Expected seven counts: $counts")
    BrowserPersistenceUsage(
      retainedBindings = counts(0),
      retainedViews = counts(1),
      // The active views have no limit, so no warning reads them: one that did would always fire.
      activeViews = Long.MaxValue,
      retainedCeremonies = counts(2),
      deliveryMaterials = counts(3),
      maxActiveViewsPerBinding = counts(4),
      maxCeremoniesPerBinding = counts(5),
      limits = limits,
      anonymousBindings = counts(6)
    )
  }

  /**
   * The eleven limits, in the order of the table's cells, with the default
   * retention policy unless another one is given. The constructor may refuse
   * them.
   */
  private def limits(
    value: Vector[Long],
    retention: BrowserRetentionPolicy = BrowserRetentionPolicy()
  ): BrowserPersistenceLimits =
    BrowserPersistenceLimits(
      retainedCeremonies = value(0).toInt,
      ceremoniesPerBinding = value(1).toInt,
      retainedBindings = value(2).toInt,
      retainedViews = value(3).toInt,
      activeViewsPerBinding = value(4).toInt,
      deliveryMaterials = value(5).toInt,
      maxDeliveries = value(6).toInt,
      pendingJobs = value(7).toInt,
      ceremonySeconds = value(8),
      deliverySeconds = value(9),
      anonymousBindings = value(10).toInt,
      retention = retention
    )

  /** The eleven limits, comma-separated, in the order of the table's cells. */
  private def showLimits(made: BrowserPersistenceLimits): String =
    Vector[Long](
      made.retainedCeremonies,
      made.ceremoniesPerBinding,
      made.retainedBindings,
      made.retainedViews,
      made.activeViewsPerBinding,
      made.deliveryMaterials,
      made.maxDeliveries,
      made.pendingJobs,
      made.ceremonySeconds,
      made.deliverySeconds,
      made.anonymousBindings
    ).mkString(",")

  private def showRetention(made: BrowserRetentionPolicy): String =
    Vector(
      made.idleBindingSeconds,
      made.idleViewSeconds,
      made.historySeconds,
      made.maxSessionSeconds,
      made.workIntervalSeconds
    ).mkString(",")

  /** Five windows, comma-separated. The constructor may refuse them. */
  private def retention(text: String): BrowserRetentionPolicy = {
    val value = cells(text, ',', 5).map(long)
    BrowserRetentionPolicy(value(0), value(1), value(2), value(3), value(4))
  }

  private def showChallenge(made: BrowserChallenge): String =
    Vector(
      showText(made.subject),
      made.credentialVersion.toString,
      made.policyVersion.toString,
      showText(made.reference)
    ).mkString(":")

  val table: ModelTable = ModelTable(
    "capacity",
    Map(
      // One count and one limit for all seven resources.
      "warnings" -> { row =>
        val limit = long(row(1)).toInt
        val limits = BrowserPersistenceLimits(
          retainedCeremonies = limit,
          ceremoniesPerBinding = limit,
          retainedBindings = limit,
          retainedViews = limit,
          activeViewsPerBinding = limit,
          deliveryMaterials = limit,
          anonymousBindings = limit
        )
        val counted   = usage(Vector.fill(7)(long(row(0))), limits)
        val atPercent = long(row(2)).toInt
        built(counted.warnings(atPercent))(show)
      },
      "warningsEach" -> { row =>
        val counted = usage(row.map(long), BrowserPersistenceLimits())
        built(counted.warnings(80))(show)
      },
      // Seven counts, then a limit of its own for each resource, then the percentage.
      "warningsDistinct" -> { row =>
        val value = row.map(long)
        if (value.size != 19) sys.error(s"Expected seven counts, eleven limits and a percentage: $row")
        val counted = usage(value.take(7), limits(value.slice(7, 18)))
        built(counted.warnings(value(18).toInt))(show)
      },
      // Eleven limits and a retention policy, which may be missing. Limits that exist keep both.
      "limits" -> { row =>
        if (row.size != 12) sys.error(s"Expected eleven limits and a retention policy: $row")
        val value  = row.take(11).map(long)
        val policy = nullable(row(11))(retention)
        built(limits(value, policy))(made => s"${showLimits(made)}/${showRetention(made.retention)}")
      },
      // Seven counts and the limits, which may be missing. Usage that exists keeps both.
      "usage" -> { row =>
        if (row.size != 8) sys.error(s"Expected seven counts and the limits: $row")
        val counts = row.take(7).map(long)
        val stated = nullable(row(7))(text => limits(cells(text, ',', 11).map(long)))
        built(usage(counts, stated))(made =>
          Vector(
            made.retainedBindings,
            made.retainedViews,
            made.retainedCeremonies,
            made.deliveryMaterials,
            made.maxActiveViewsPerBinding,
            made.maxCeremoniesPerBinding,
            made.anonymousBindings
          ).mkString(",") + "/" + showLimits(made.limits)
        )
      },
      "retention" -> { row =>
        val value = row.map(long)
        if (value.size != 5) sys.error(s"Expected five windows: $row")
        built(BrowserRetentionPolicy(value(0), value(1), value(2), value(3), value(4)))(showRetention)
      },
      // The two records of `BrowserModels.scala` that check a subject, a reference and versions.
      // A principal that exists gives its stamp. A text and the expiry may be missing.
      "hostPrincipal" -> { row =>
        val (subject, securityVersion, policyVersion) = (nullable(row(0))(text), long(row(1)), long(row(2)))
        val expiresAt                                 = nullable(row(3))(instant)
        built(HostPrincipal((), subject, securityVersion, policyVersion, expiresAt).stamp)(stamp =>
          Vector(
            showText(stamp.subject),
            stamp.securityVersion.toString,
            stamp.policyVersion.toString,
            showNullable(stamp.expiresAt)(Codec.show)
          ).mkString(":")
        )
      },
      "browserChallenge" -> { row =>
        val (subject, credentialVersion, policyVersion, reference) =
          (nullable(row(0))(text), long(row(1)), long(row(2)), nullable(row(3))(text))
        built(BrowserChallenge(subject, credentialVersion, policyVersion, reference))(showChallenge)
      },
      // A stored challenge: `None` where the constructor throws.
      "reconstituteChallenge" -> { row =>
        val (subject, credentialVersion, policyVersion, reference) =
          (nullable(row(0))(text), long(row(1)), long(row(2)), nullable(row(3))(text))
        showFound(BrowserChallenge.reconstitute(subject, credentialVersion, policyVersion, reference))(showChallenge)
      }
    )
  )
}
