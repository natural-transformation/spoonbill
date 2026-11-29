// Compiled only into the v8 variant. Spoonbill 12.0 moved the pure core types
// to spoonbill.core.auth; 8.0.1 keeps them in spoonbill.auth. These aliases let
// the guarded sources compile unchanged against both.
package spoonbill.core.auth

export spoonbill.auth.{BrowserConfiguration, BrowserOwnership, BrowserProviderScope, HostPrincipal}
