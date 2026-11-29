// Compiled only into a checkout whose device id and session id are `String`,
// next to a benchmark fixture that builds them through the factories of 12.0.
// id-layout.sh tells such a checkout apart; it may have either package layout.
// The factories accept every string, as such a checkout itself does.
package spoonbill.core.security

type DeviceId = String
object DeviceId { def fromString(value: String): Option[DeviceId] = Some(value) }
type SessionId = String
object SessionId { def fromString(value: String): Option[SessionId] = Some(value) }
