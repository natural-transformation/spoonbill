// Compiled only into a checkout from before 12.0, next to a benchmark fixture
// written for 12.0. 12.0 moved these pure core types from spoonbill.security to
// spoonbill.core.security. The aliases let the fixture keep its 12.0 imports in
// both checkouts, so both sides compile the same workload. Spoonbill 2.0.0 and
// the 11.x revisions that the benchmarks name have every name here.
package spoonbill.core.security

export _root_.spoonbill.security.{Identifiers, Versions, ViewFence}

// 12.0 also gave the device id and the session id types of their own here,
// built through a checked `fromString`; before it both were `String`. A checkout
// of main between the package move and these types has neither, so fixtures
// that build ids do not compile against it.
type DeviceId = String
object DeviceId { def fromString(value: String): Option[DeviceId] = Some(value) }
type SessionId = String
object SessionId { def fromString(value: String): Option[SessionId] = Some(value) }
