// Compiled only into a checkout from before 12.0, next to a benchmark fixture
// written for 12.0. 12.0 moved these pure core types from spoonbill.security to
// spoonbill.core.security. The aliases let the fixture keep its 12.0 imports in
// both checkouts, so both sides compile the same workload. Spoonbill 2.0.0 and
// the 11.x revisions that the benchmarks name have every name here.
package spoonbill.core.security

export _root_.spoonbill.security.{Identifiers, Versions, ViewFence}
