// Compiled only into a checkout from before 12.0, next to a benchmark fixture
// written for 12.0. 12.0 moved these pure core types from spoonbill.auth to
// spoonbill.core.auth. Spoonbill 2.0.0 has no spoonbill.auth; 8.0.1, which the
// event-latency harness compares, has every name here.
package spoonbill.core.auth

export _root_.spoonbill.auth.{BrowserConfiguration, BrowserOwnership, BrowserProviderScope, HostPrincipal}
