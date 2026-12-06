package spoonbill.core.formal

import Codec.*
import spoonbill.core.auth.*

/**
 * The limits, the retention policy, the capacity warnings and the checked
 * records against their models.
 */
private[formal] object CapacityModel {
  private def show(warnings: Vector[BrowserCapacityWarning]): String =
    warnings.map(showWarning).mkString(",")

  /**
   * The eight counts, in the order of the constructor and of the table's
   * cells. The constructor may refuse them. The active views have no limit,
   * so no warning reads them; the rows give them values of their own.
   */
  private def usage(counts: Vector[Long], limits: BrowserPersistenceLimits): BrowserPersistenceUsage = {
    if (counts.size != 8) sys.error(s"Expected eight counts: $counts")
    BrowserPersistenceUsage(
      retainedBindings = counts(0),
      retainedViews = counts(1),
      activeViews = counts(2),
      retainedCeremonies = counts(3),
      deliveryMaterials = counts(4),
      maxActiveViewsPerBinding = counts(5),
      maxCeremoniesPerBinding = counts(6),
      limits = limits,
      anonymousBindings = counts(7)
    )
  }

  /** A warning: `name:used:limit:exhausted`. */
  private def showWarning(warning: BrowserCapacityWarning): String =
    s"${warning.resource}:${warning.used}:${warning.limit}:${warning.exhausted}"

  /** A stamp: `subject:securityVersion:policyVersion:expiresAt`, as the table writes it. */
  private def showStamp(stamp: HostPrincipalStamp): String =
    Vector(
      showText(stamp.subject),
      stamp.securityVersion.toString,
      stamp.policyVersion.toString,
      showNullable(stamp.expiresAt)(Codec.show)
    ).mkString(":")

  /** A stamp that the table writes, which its constructor builds. */
  private def stamp(text: String): HostPrincipalStamp = {
    val part = cells(text, ':', 4)
    HostPrincipalStamp(Codec.text(part(0)), long(part(1)), long(part(2)), instant(part(3)))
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
      // One count for all eight counts and one limit for all seven resources.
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
        val atPercent = long(row(2)).toInt
        built(usage(Vector.fill(8)(long(row(0))), limits).warnings(atPercent))(show)
      },
      "warningsEach" -> { row =>
        built(usage(row.map(long), BrowserPersistenceLimits()).warnings(80))(show)
      },
      // Eight counts, then a limit of its own for each resource, then the percentage.
      "warningsDistinct" -> { row =>
        val value = row.map(long)
        if (value.size != 20) sys.error(s"Expected eight counts, eleven limits and a percentage: $row")
        built(usage(value.take(8), limits(value.slice(8, 19))).warnings(value(19).toInt))(show)
      },
      // A warning by its constructor: a resource, which may be missing, a use and a limit.
      "capacityWarning" -> { row =>
        val resource = nullable(row(0))(BrowserCapacityResource.valueOf)
        built(BrowserCapacityWarning(resource, long(row(1)), long(row(2))))(showWarning)
      },
      "resourceName" -> (row => BrowserCapacityResource.valueOf(row(0)).toString),
      // Eleven limits and a retention policy, which may be missing. Limits that exist keep both.
      "limits" -> { row =>
        if (row.size != 12) sys.error(s"Expected eleven limits and a retention policy: $row")
        val value  = row.take(11).map(long)
        val policy = nullable(row(11))(retention)
        built(limits(value, policy))(made => s"${showLimits(made)}/${showRetention(made.retention)}")
      },
      // Eight counts and the limits, which may be missing. Usage that exists keeps both.
      "usage" -> { row =>
        if (row.size != 9) sys.error(s"Expected eight counts and the limits: $row")
        val counts = row.take(8).map(long)
        val stated = nullable(row(8))(text => limits(cells(text, ',', 11).map(long)))
        built(usage(counts, stated))(made =>
          Vector(
            made.retainedBindings,
            made.retainedViews,
            made.activeViews,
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
        // Shown through the principal's own accessors, which read its stamp.
        built(HostPrincipal((), subject, securityVersion, policyVersion, expiresAt))(made =>
          Vector(
            showText(made.subject),
            made.securityVersion.toString,
            made.policyVersion.toString,
            showNullable(made.expiresAt)(Codec.show)
          ).mkString(":")
        )
      },
      // The stamp checks itself: its constructor, and a stored stamp, `None` where the constructor throws.
      "hostPrincipalStamp" -> { row =>
        val (subject, securityVersion, policyVersion) = (nullable(row(0))(text), long(row(1)), long(row(2)))
        built(HostPrincipalStamp(subject, securityVersion, policyVersion, nullable(row(3))(instant)))(showStamp)
      },
      "reconstituteStamp" -> { row =>
        val (subject, securityVersion, policyVersion) = (nullable(row(0))(text), long(row(1)), long(row(2)))
        showFound(HostPrincipalStamp.reconstitute(subject, securityVersion, policyVersion, nullable(row(3))(instant)))(
          showStamp
        )
      },
      // A principal of a stamp, which may be missing.
      "principalOfStamp" -> (row => built(HostPrincipal((), nullable(row(0))(stamp)))(made => showStamp(made.stamp))),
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
