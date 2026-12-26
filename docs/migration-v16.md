# Migrating to Spoonbill 16.0

Upgrade all Spoonbill modules to `16.0.0` together and recompile the application,
adapters and tests. The browser protocol and storage schema are unchanged from
15.0.0. If upgrading from an earlier version, first follow the
[15.0 migration guide](migration-v15.md).

## Custom access implementations

**This is the breaking change.** Classes that implement `Context.BaseAccess`
or `Context.Access` now need both methods. `maybeTransition` used to have a
final implementation. `maybeTransitionForce` is new. A wrapper can delegate
to an underlying access with the same effect and state types.

```scala
def maybeTransition(f: PartialFunction[S, S]): F[Unit] =
  underlying.maybeTransition(f)

def maybeTransitionForce(f: PartialFunction[S, S]): F[Boolean] =
  underlying.maybeTransitionForce(f)
```

If you own the queue, evaluate the partial function at most once in the queued turn
against the state left by earlier turns. Allocate a fresh entry each time a
lazy effect runs. Propagate transition and render failures to the forced caller.

## Calls to partial transitions

Existing calls compile as before. Check whether your application relied on a
render or an extension's `onState` callback when the function did not match.

| What the turn does | State write and render | Result of `maybeTransitionForce` |
| --- | --- | --- |
| No match, missing focus or rejected scoped write | Skipped | `false` as soon as the turn decides to skip |
| Match, including a writable identity update | Requested | `true` after the server render |
| Transition or render fails | Depends on when it failed | The effect fails |

A scoped setter can reject a result after the function ran. Keep the function
pure. An earlier render may still be pending when `false` arrives. Use
`afterRender` for work that needs its elements. This requests a forced identity
transition and waits for server rendering. Browser paint happens independently.

- To request a render even on a miss, add a `case state => state` fallback.
  A scoped fallback needs a present, writable focus. Use an identity transition
  on the outer access when the focus may be absent or unwritable.
- Update testkit assertions that count `Action.Transition`. Skipped turns
  record none. A matched identity still records one.
- Running the same lazy `transition`, `transitionAsync` or `maybeTransition`
  effect twice now enqueues two turns. Check retry and repeat logic that used
  to depend on the second execution doing nothing.

## Browser event handlers

On guarded views that publish revisions and on resumable unguarded pages,
setting a property no longer invalidates unrelated DOM events. For example,
changing a heading leaves a pending click on a separate button eligible.
A newer render still invalidates the click. A property change on the target,
an ancestor or a descendant also invalidates it.

Review handlers that show an overlay to prevent duplicate work. A separate
overlay leaves pending button clicks eligible. Disabling the button only
filters older clicks still awaiting handler selection when the server
publishes the change. Claim one-time work atomically on the server or make
the operation safe to repeat.

Custom callbacks still require the current revision. Guarded history changes
can now cross a property update without reconnecting. See the
[release notes](../CHANGELOG.md#1600--2026-12-26) and
[user guide](user-guide.adoc#low-level-event-handlers-and-transitions).
