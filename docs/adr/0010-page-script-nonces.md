# ADR 0010 — Only Spoonbill's scripts receive the page nonce

Implemented for the 15.0 development line.

## Context

Spoonbill starts a rendered page with an inline assignment to `window.kfg`
and an external client bundle. A pending session replacement serves a
different document with one recovery script. Applications can also put
scripts in their documents, including in the head. Automatically giving
every script a nonce would authorize code the application had never
chosen to trust.

## Decision

The [page route](../../modules/spoonbill/src/main/scala/spoonbill/server/internal/SpoonbillServiceImpl.scala)
creates a fresh nonce per HTML response when the application configures a
policy. The application supplies the directives. Building the policy comes
before session preparation so a failure cannot leave a session behind or
send an unprotected page.

Only [the two startup scripts](../../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/PageService.scala)
or [the single recovery script](../../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/AuthenticationCompletionService.scala)
receive that nonce. The renderer never passes it to the application document.
The nonce authorizes the whole configuration assignment, so the server
encodes the mount path and connection-lost notice as data on every page,
including pages with the policy disabled.

A view can outlive a connection or be shared by multiple documents. Its
state, storage and live frames carry no nonce. A reset builds inert copies
of the startup scripts. A full navigation gets a new document and nonce.

## Alternatives and consequences

The [example policy](../user-guide.adoc#content-security-policy) allows
same-origin script files. Application inline scripts can silently stop
working, including during live updates. Move them to same-origin files
where appropriate.

With `script-src 'nonce-…' 'strict-dynamic'`, Chromium and WebKit blocked
application inline scripts and same-origin script files in the initial HTML.
Both ran without a nonce when the trusted [Spoonbill client](../../modules/spoonbill/src/main/es6/spoonbill.js)
created their elements during an ordinary live update. The
[renderer tests](../renderer-acceptance.md#page-startup-cases) cover both
policies. We leave script execution during ordinary updates to the browser.
Making all script elements inert during updates would also stop same-origin
files that applications can use under the example policy.

Stamping every script in rendered markup would remove the application's
ability to distinguish trusted scripts. Passing a nonce through state would
also tie a shared view to one response. The
[page route tests](../../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/PagePolicyRouteSpec.scala)
cover application inline and external scripts. The
[browser checks](../browser-tests.md) cover reconnects and session recovery.

## When to revisit, and what a redesign has to keep

Revisit when an application needs inline scripts in its views or its own
document scripts under a strict policy. Any future API for granting the
nonce to application scripts must require an explicit choice for each
script. Keep the nonce local to its document and out of application state,
stores and live frames. For live updates the client could read the nonce
at startup, before a reset replaces the original script elements.
