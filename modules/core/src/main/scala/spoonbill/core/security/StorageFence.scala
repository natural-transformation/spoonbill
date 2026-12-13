package spoonbill.core.security

/**
 * The repository has selected a fresh page by key. Check its current generation
 * and deadline again in the transaction that claims or expires it. Both times
 * are milliseconds on the same monotone store clock.
 */
private[spoonbill] object StorageFence {
  private def eligible(current: Long, requested: Long, now: Long, deadline: Long): Boolean =
    current > 0L && current == requested && now >= 0L && deadline > 0L

  def canClaim(current: Long, requested: Long, now: Long, deadline: Long): Boolean =
    eligible(current, requested, now, deadline) && now < deadline

  def canExpire(current: Long, requested: Long, now: Long, deadline: Long): Boolean =
    eligible(current, requested, now, deadline) && now >= deadline
}
