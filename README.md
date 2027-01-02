<p align="center">
  <img src="spoonbill.svg" width="260" />
</p>

# Spoonbill

Spoonbill is a server-side single-page application framework for Scala 3.
The browser runs a small JS bridge. The server owns all application state and renders UI updates.
Client and server are combined into a single app without any REST protocol in the middle.

## Why?

* A shared browser runtime that does not grow with application code
* Comparable to static HTML client-side RAM consumption
* Indexable pages out of the box
* Routing out of the box
* Build extremely large app without increasing size of the page
* No need to make CRUD REST service
* Connect to infrastructure (DBMS, Message queue) directly from application
* Coordinate browser authentication in Scala with atomic memory or PostgreSQL host transactions

Each application gets a bounded in-memory page store by default. To share
pages across processes, configure a PostgreSQL page store or implement
the repository contract. Browser authentication keeps its own provider.

For PostgreSQL browser authentication, inline snapshots remain the default.
An optional external payload adapter stores immutable bytes while the
provider retains authority, ownership and revision checks. Use
`spoonbill-recovery-testkit` to qualify a payload adapter.

## Getting Started

```scala
// build.sbt
libraryDependencies += "com.natural-transformation" %% "spoonbill" % "16.0.0"
```

[Spoonbill 16.0.0](https://github.com/natural-transformation/spoonbill/releases/tag/v16.0.0)
targets Scala 3. It keeps clicks current across unrelated property updates
and skips unmatched partial transitions. Upgrade all modules together and
recompile. Custom `Context.BaseAccess` implementations must implement both
partial transition methods. See the [16.0 migration guide](docs/migration-v16.md)
and [release notes](CHANGELOG.md#1600--2026-12-26).

If upgrading from 14.x or earlier, first follow the
[15.0 migration guide](docs/migration-v15.md) for managed service handles,
bounded page storage and client rollout. Check state serialization and
drain older writers before deploying.

Version 14 makes the core's ids, keys, names and records check
themselves and holds the browser settings in one checked policy; follow the
[14.0 migration guide](docs/migration-v14.md), which also says which states
that 13.x stored to remove before 14.0 starts, and see the
[14.0.0 changelog](CHANGELOG.md#1400--2026-12-10). Deployments on 12.x first
follow the [13.0.0 changelog](CHANGELOG.md#1300--2026-12-03), which moves
`spoonbill-pekko` to Pekko 2. Deployments older than 12 apply the
[12.0 migration guide](docs/migration-v12.md) first. It covers
packages, value types, session and JDBC ownership modes, and the PostgreSQL V8
schema upgrade. Deployments older than 11 apply the
[11.0 migration guide](docs/migration-v11.md) first. When upgrading from
before 10, also follow the [10.0 migration guide](docs/migration-v10.md). Its
V7 schema cutover applies to all JDBC deployments, including inline-only
deployments. Start with the
[user guide](docs/user-guide.adoc) and [working examples](examples/). See the
[browser authentication example](examples/browser-auth/) for password/factor
login, recovery, protected actions and logout without application JavaScript.
Its shared UI runs natively in cats-effect IO or Future; the
[guide](docs/browser-authentication.md#run-the-synthetic-application) starts with
the managed IO application.

| Module | Responsibility |
| --- | --- |
| `spoonbill-core` | Pure immutable security and ceremony decisions |
| `spoonbill` | Application runtime, browser coordinator and memory provider |
| `spoonbill-security-jdbc` | PostgreSQL page storage, browser authentication, transaction and snapshot integration |
| `spoonbill-recovery-testkit` | Conformance laws and reference fixtures for portable recovery adapters |
| `spoonbill-auth-testkit` | Conformance laws and the fixture contract for browser persistence providers |
| `spoonbill-storage-testkit` | Conformance laws and the fixture contract for page storage adapters |
| `spoonbill-pekko` | Native Scala 3 Pekko HTTP/WebSocket adapter |

## Documentation

* [Docs](https://natural-transformation.com/open-source/spoonbill/overview)
* [User guide](docs/user-guide.adoc)
* [Runtime architecture decisions](docs/adr/README.md)
* [Future effect instances and migration](docs/effect-future-instances.md)
* [Browser authentication](docs/browser-authentication.md)
* [Shared PostgreSQL browser authentication](docs/clustered-browser-authentication.md)
* [Qualifying a payload adapter](docs/recovery-adapter-qualification.md) — portable UI recovery for external snapshot storage
* [Qualifying a page storage adapter](docs/state-storage-ownership-design.md#qualifying-a-page-storage-adapter) — repository protocol and `spoonbill-storage-testkit`
* [Next major release](docs/migration-v17.md) — files, response ownership and actor HTTP listeners (unreleased)
* [Migrating to 16.0](docs/migration-v16.md) — partial transitions, custom access classes and browser events
* [Migrating to 15.0](docs/migration-v15.md) — managed hosting, page ownership, serialization and wire compatibility
* [Migrating to 14.0: checked ids and names, one browser policy, browser origins and the heartbeat limit](docs/migration-v14.md)
* [Migrating to 12.0: packages, value types and the V8 schema](docs/migration-v12.md)
* [Migrating to 11.0: extensions, Future instances and streams](docs/migration-v11.md)
* [Migrating to 10.0: Avocet 2 and portable UI recovery](docs/migration-v10.md)
* [Migrating to 8.0: bounded resources and retention](docs/migration-v8.md)
* [Migrating to 7.0: explicit state updates](docs/migration-v7.md)
* [Migrating to 5.0](docs/migration-v5.md)
* [Migrating to 4.0](docs/migration-v4.md)
* [Migrating to 3.0](docs/migration-3.0.md)
* [Migrating to 2.0](docs/migration-2.0.md)
* [Changelog](CHANGELOG.md)

## Design

Spoonbill is a server-side SPA framework built on top of **Avocet**.
The browser runs a small JS bridge.
The server owns the application state and renders UI updates.

### High-level architecture

Spoonbill keeps the "real app" on the server.
The client is responsible for:

- applying DOM changes sent by the server
- sending user events back to the server

```mermaid
flowchart LR
  Browser["Browser<br/>Spoonbill JS bridge"] <-->|WebSocket| Frontend["Frontend"]
  Frontend --> App["ApplicationInstance<br/>(one session)"]
  App --> State["StateManager / PageStorage"]
  App --> Render["Avocet DiffRenderContext<br/>render + diff"]
  App --> Router["Router (optional)"]
```

### Core runtime pieces

- **`ApplicationInstance[F, S, M]`**: one running session. It owns the render loop and the `Frontend`. It announces each top-level state write and each published message to an optional observer, the extension runtime.
- **`Frontend[F]`**: parses incoming client messages into typed streams (`domEventMessages`, `browserHistoryMessages`) and sends DOM changes back.
- **`ComponentInstance[F, ...]`**: applies the Avocet document to the render context, collects event handlers, and runs transitions.
- **`Effect[F[_]]`**: Spoonbill abstracts over the effect type (Future / cats-effect / ZIO / etc).

### Render/update loop

When state changes, Spoonbill re-renders and computes a diff using Avocet.
The server then ships a compact "DOM patch" to the browser.

```mermaid
sequenceDiagram
  participant B as Browser
  participant F as Frontend
  participant A as ApplicationInstance
  participant C as ComponentInstance
  participant L as Avocet DiffRenderContext

  B->>F: DomEventMessage(targetId, eventType, eventCounter)
  F->>A: domEventMessages stream
  A->>C: look up handlers by (targetId,eventType)
  C->>C: transition() -> enqueue state update
  A->>A: onState(...) render tick
  A->>L: swap() + reset()
  A->>C: applyRenderContext(...)
  A->>L: finalizeDocument()
  A->>F: performDomChanges(diff)
  F->>B: apply DOM patch
```

### Deterministic ids and "outdated DOM" protection

Spoonbill relies on Avocet's deterministic ids (like `1_2_1`) for:

- mapping DOM events back to server-side handlers
- ensuring events from an outdated DOM are ignored

The client attaches an `eventCounter` to each event.
The server tracks counters per `(targetId, eventType)` and only accepts events that match the current counter.
After handling a valid event, it increments the counter and tells the client the new value.

### Startup paths (why dev mode is special)

`ApplicationInstance.initialize()` has two important startup modes:

- **pre-rendered page**: the browser already shows the initial DOM, so Spoonbill registers handlers and starts streams without needing an initial diff.
- **dev mode saved render-context**: when `spoonbill.dev=true` and a saved render-context exists, Spoonbill loads it and diffs against it to update the browser after reloads.

```mermaid
flowchart TD
  Init["initialize()"] --> Check{"dev mode saved?"}
  Check -- yes --> Saved["load saved render-context<br/>diff + apply changes"]
  Check -- no --> Pre["pre-rendered page<br/>no initial diff"]
  Saved --> Streams["start dom/history/state streams"]
  Pre --> Streams
```

## Testing With `spoonbill-testkit`

Spoonbill includes a renderer-level testkit (`modules/testkit`) for testing UI behavior without running a real browser session.

Key pieces:
- `PseudoHtml.render(dom)` renders an Avocet node to pseudo DOM and keeps:
  - DOM id to `ElementId` mapping
  - event handlers
- `Browser.event(...)` simulates event propagation and returns captured actions (`Publish`, `Transition`, `PropertySet`, and so on).

### Selector helpers

`PseudoHtml` provides:
- `byAttrEquals(name, value)` for exact attribute matching
- `firstByTag(tagName)` for first-match tag lookup

```scala
val pd = PseudoHtml.render(dom).pseudoDom

val submitButtonId = pd.byAttrEquals("name", "submit").headOption.map(_.id)
val firstDivId = pd.firstByTag("div").map(_.id)
```

### Targeting by `ElementId`

When a renderer uses explicit `elementId(...)`, tests can target that Spoonbill id directly:

```scala
val clickTarget = elementId(Some("click-target"))

val actionsF =
  Browser().eventByElementId(
    state = initialState,
    dom = dom,
    event = "click",
    targetElementId = clickTarget
  )
```

### Advanced targeting with element map

For full control, use the overload that exposes the Avocet-to-`ElementId` map:

```scala
Browser().event(
  state = initialState,
  dom = dom,
  event = "click",
  target = (_, elementMap) =>
    elementMap.collectFirst { case (domId, eid) if eid == clickTarget => domId },
  eventData = ""
)
```

### Run tests

```bash
nix develop --command sbt test
```

## Project History

Spoonbill is a continuation and rebranding of [Korolev](https://github.com/natural-transformation/korolev), originally created by [Aleksey Fomkin](https://github.com/fomkin).

Breaking changes from [Korolev](https://github.com/natural-transformation/korolev):

- **Renamed** from Korolev to Spoonbill
- **Scala 3 only** — Scala 2.13 support has been dropped
- **Avocet** replaces the Levsha virtual DOM library

For the original article:
- [Korolev: Slimming pill for Web](https://dev.to/fomkin/korolev-slimming-pill-for-web-549a)
