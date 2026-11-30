package spoonbill.core.security

import java.time.Instant

/**
 * How the core decisions compare the time of a decision with a deadline. A
 * missing time is never before a deadline, and nothing is before a missing
 * deadline. So a decision that is given a missing time answers as it does once
 * the deadline has passed: it fails closed instead of throwing out of its
 * `Either` or `Option`.
 */
private[core] object Deadlines {
  def before(now: Instant, deadline: Instant): Boolean =
    now != null && deadline != null && now.isBefore(deadline)
}
