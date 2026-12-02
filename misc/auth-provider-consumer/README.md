# External Browser Persistence Provider Consumer

Standalone sbt project outside `spoonbill.*` (package `authconsumer`) that implements
`ReplacementBrowserPersistence[Future, Direct, P]` independently against published
`spoonbill` and `spoonbill-auth-testkit` artifacts.

It proves that external providers can implement ordinary and replacement authentication,
deliver encrypted credentials via `spoonbill.security.CredentialVault`, pass the full
`BrowserPersistenceConformance` and `BrowserReplacementConformance` suites, and wire
into `BrowserAuthentication` without package-private access or JDBC dependencies.

## Running locally

Publish the needed artifacts from the repository root, then run this project:

```bash
env -u JAVA_HOME SBT_NATIVE_CLIENT=false nix develop --no-write-lock-file --command \
  sbt --batch --supershell=false -Dsbt.server.autostart=false \
    'core/publishLocal' 'bytes/publishLocal' 'effect/publishLocal' \
    'web/publishLocal' 'spoonbill/publishLocal' 'authTestkit/publishLocal'

env -u JAVA_HOME SBT_NATIVE_CLIENT=false nix develop --no-write-lock-file --command \
  bash -c 'cd misc/auth-provider-consumer && sbt --batch --supershell=false -Dsbt.server.autostart=false verifyKitGraph test'
```
