// Compiled only into a checkout from before 12.0, next to a benchmark fixture
// written for 12.0. 12.0 moved these pure core types from spoonbill.auth and
// spoonbill.security to spoonbill.core.*. The aliases let the fixture keep its
// 12.0 imports in both checkouts, so both sides compile the same workload.
// Every name here exists in Spoonbill 8.0.1 and later.
package spoonbill.core {
  package auth {
    export _root_.spoonbill.auth.{BrowserConfiguration, BrowserOwnership, BrowserProviderScope, HostPrincipal}
  }
  package security {
    export _root_.spoonbill.security.{Identifiers, Versions, ViewFence}
  }
}
