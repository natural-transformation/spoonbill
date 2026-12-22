package spoonbill.state.ownership

import scala.concurrent.ExecutionContext
import StorageProtocol.*

/** Host resources and budgets for a single remote storage namespace.
  * The host owns the repository clients and all executors.
  */
object RemoteStorage {
  /** All six clients must address the same namespace. Reserve connections
    * and workers independently so a stuck application cannot delay renewal
    * or keep the service from resolving a cancelled claim.
    */
  final case class Clients[F[_]](
    control: StateRepository[[A] =>> A],
    renders: RenderRepository,
    cleanup: StateRepository[[A] =>> A],
    acquisitions: StateRepository[[A] =>> A],
    releases: StateRepository[[A] =>> A],
    pages: StateRepository[F]
  ) {
    require(control != null && renders != null && cleanup != null && acquisitions != null && releases != null && pages != null)
    require(control.limits != null && control.limits == renders.limits && control.limits == cleanup.limits &&
      control.limits == acquisitions.limits && control.limits == releases.limits && control.limits == pages.limits,
      "Remote page clients must share the same limits")
    private val ids = List(control.storeId, renders.storeId, cleanup.storeId, acquisitions.storeId,
      releases.storeId, pages.storeId)
    private[spoonbill] def identified: Boolean = ids.forall(id => id != null && id.exists(_ != null))
    require(ids.forall(_ != null) && ids.flatten.distinct.size <= 1, "Remote page clients must share a store id")
    require(control.limits.namespace == Namespace.Unguarded || identified,
      "Guarded clients must identify their namespace")
  }

  /** Each role needs an independent asynchronous worker. A worker that
    * rejects dispatch must throw instead of silently dropping the task.
    */
  final case class Workers(
    control: ExecutionContext,
    render: ExecutionContext,
    cleanup: ExecutionContext,
    acquire: ExecutionContext,
    release: ExecutionContext
  )

  final case class Settings(lease: LeaseSettings, render: RenderSettings, ownership: OwnershipSettings) {
    require(lease != null && render != null && ownership != null)
  }

  /** Renew every period. Subtract the margin from the store lease to allow for clock drift. */
  final case class LeaseSettings(period: Millis, margin: Millis) {
    require(period != null && margin != null)

    private[ownership] def budget(leaseFor: Millis): Long = {
      val millis = leaseFor.value - margin.value
      require(2 * period.value < millis, "Allow two renewal ticks before the local lease deadline")
      require(millis <= Long.MaxValue / 1000000, "Lease budget must fit in monotonic nanoseconds")
      millis * 1000000
    }
  }

  /** Bound simultaneous renders, time per render and expiry candidates per sweep. */
  final case class RenderSettings(maxRenders: Int, renderWithin: Millis, sweepLimit: Int) {
    require(maxRenders > 0 && sweepLimit > 0)
    require(renderWithin != null && renderWithin.value <= Long.MaxValue / 1000000)
  }

  /** Bound active views per host and waiting edits per view. The component
    * limit applies to each view and includes the running edit.
    */
  final case class OwnershipSettings(
    maxViews: Int,
    maxQueued: Int,
    acquireWithin: Millis,
    releaseWithin: Millis,
    maxComponentEdits: Int = 1024
  ) {
    require(maxViews > 0 && maxQueued >= 0 && maxComponentEdits > 0)
    require(List(acquireWithin, releaseWithin).forall(d => d != null && d.value <= Long.MaxValue / 1000000))

    private[ownership] def validate(period: Millis, acquisition: Limits, release: Limits, pages: Limits): Unit = {
      def check(budget: Millis, limits: Limits): Unit = {
        require(2 * period.value < budget.value, "Allow two ticks before the ownership deadline")
        require(budget.value <= limits.commitWithin.value + limits.retryFor.value,
          "The ownership deadline must fit in the receipt window")
      }
      check(acquireWithin, acquisition)
      check(releaseWithin, release)
      check(releaseWithin, pages)
    }
  }
}
