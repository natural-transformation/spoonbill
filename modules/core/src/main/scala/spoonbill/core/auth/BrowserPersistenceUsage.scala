package spoonbill.core.auth

import java.util.UUID
import spoonbill.core.security.Versions.ViewOwnershipEpoch

/** Aggregate counts only, with no browser identifiers or presentation payloads.
 * Ownership retirement and safe history reclamation free separate capacities.
 */
final case class BrowserPersistenceUsage(
  retainedBindings: Long,
  retainedViews: Long,
  activeViews: Long,
  retainedCeremonies: Long,
  deliveryMaterials: Long,
  maxActiveViewsPerBinding: Long,
  maxCeremoniesPerBinding: Long,
  limits: BrowserPersistenceLimits,
  anonymousBindings: Long = 0L
) {
  // Every warning reads a limit, so usage without limits could warn about nothing.
  require(limits != null, "Missing persistence limits")
  // A count is how many records there are, never fewer than none.
  require(
    Vector(
      retainedBindings,
      retainedViews,
      activeViews,
      retainedCeremonies,
      deliveryMaterials,
      maxActiveViewsPerBinding,
      maxCeremoniesPerBinding,
      anonymousBindings
    ).forall(_ >= 0),
    "Negative persistence usage"
  )

  /**
   * Poll from an administrative monitoring task, not a public request. Active
   * capacity and reclaimed history are tracked separately. Per-binding maxima deliberately
   * reveal no binding identifiers.
   */
  def warnings(atPercent: Int = 80): Vector[BrowserCapacityWarning] = {
    require(atPercent > 0 && atPercent <= 100, "Warning percentage must be in 1..100")
    Vector(
      BrowserCapacityWarning(BrowserCapacityResource.RetainedBindings, retainedBindings, limits.retainedBindings),
      BrowserCapacityWarning(BrowserCapacityResource.AnonymousBindings, anonymousBindings, limits.anonymousBindings),
      BrowserCapacityWarning(BrowserCapacityResource.RetainedViews, retainedViews, limits.retainedViews),
      BrowserCapacityWarning(BrowserCapacityResource.RetainedCeremonies, retainedCeremonies, limits.retainedCeremonies),
      BrowserCapacityWarning(BrowserCapacityResource.DeliveryMaterials, deliveryMaterials, limits.deliveryMaterials),
      BrowserCapacityWarning(
        BrowserCapacityResource.ActiveViewsPerBinding,
        maxActiveViewsPerBinding,
        limits.activeViewsPerBinding
      ),
      BrowserCapacityWarning(
        BrowserCapacityResource.CeremoniesPerBinding,
        maxCeremoniesPerBinding,
        limits.ceremoniesPerBinding
      )
    ).filter(value => value.used >= (value.limit * atPercent + 99L) / 100L)
  }
}

/**
 * A capacity that a warning names. Each prints as the name of its count, as
 * log lines and metric names use it: `RetainedBindings` prints
 * `retainedBindings`. Scala's `valueOf` reads the case names, not these.
 */
enum BrowserCapacityResource(val name: String) {
  case RetainedBindings      extends BrowserCapacityResource("retainedBindings")
  case AnonymousBindings     extends BrowserCapacityResource("anonymousBindings")
  case RetainedViews         extends BrowserCapacityResource("retainedViews")
  case RetainedCeremonies    extends BrowserCapacityResource("retainedCeremonies")
  case DeliveryMaterials     extends BrowserCapacityResource("deliveryMaterials")
  case ActiveViewsPerBinding extends BrowserCapacityResource("activeViewsPerBinding")
  case CeremoniesPerBinding  extends BrowserCapacityResource("ceremoniesPerBinding")

  override def toString: String = name
}

final case class BrowserCapacityWarning(resource: BrowserCapacityResource, used: Long, limit: Long) {
  // A warning names a capacity, counts what it uses and compares that with a
  // limit, which every limit of `BrowserPersistenceLimits` keeps above zero.
  require(resource != null, "Missing capacity resource")
  require(used >= 0 && limit > 0, "Not a capacity warning")
  def exhausted: Boolean = used >= limit
}

/** An administrative lookup result, never an authorization credential.
 * A retirement must still authorize its caller and compare this exact fence.
 */
final case class BrowserOwnedView(
  scope: BrowserProviderScope,
  viewId: String,
  ownerId: UUID,
  epoch: ViewOwnershipEpoch
) {
  override def toString: String = "BrowserOwnedView(<redacted>)"
}

/** A bounded page; concurrent ownership changes can alter subsequent pages. */
final case class BrowserOwnedViewPage(views: Vector[BrowserOwnedView], nextAfter: Option[String]) {
  // A fixed text, as for the views themselves: it reads no field, so it also
  // holds for a page whose views are missing.
  override def toString: String = "BrowserOwnedViewPage(<redacted>)"
}
