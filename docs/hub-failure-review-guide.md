# Review the hub failure fix

A subscriber requests a value, then leaves while the source is still
reading. Its pending pull ends normally. If the read later fails with
no subscribers, the public hub now reports the original error once.
Previously the only remaining clue was `Hub is closed` on a later
subscription.

## Review on GitHub

Open **Files changed** and follow one read through these files.

1. [Hub.scala](../modules/effect/src/main/scala/spoonbill/effect/Hub.scala)
   supplies the fallback to the router. A router embedded in another
   owner has no default reporting callback. This lets that owner decide
   how to account for a failure without a second report.
2. [StreamRoutingMachine.scala](../modules/effect/src/main/scala/spoonbill/effect/StreamRoutingMachine.scala)
   decides when a failure has no subscriber. Replay the decision after
   failure, after EOF and with a replacement lane in the model tests.
3. In [StreamRoutingRuntime.scala](../modules/effect/src/main/scala/spoonbill/effect/StreamRoutingRuntime.scala),
   inspect `fail` alongside `cancelLane` and `newLane`. The first transition
   from open to failed decides who receives the error. A replacement
   subscriber that joined during the read counts even before its first
   pull. If the hub is empty, the dispatcher invokes the fallback after
   releasing the monitor.
4. [HubTerminalSpec.scala](../modules/effect/src/test/scala/spoonbill/effect/HubTerminalSpec.scala)
   controls publication with a promise. Check that the canceled pull
   still gets EOF, the source stays uncanceled and late subscription
   still fails. [ADR 0002](adr/0002-stream-routing-and-effect-instances.md)
   defines the limit of this guarantee. A subscriber present at
   publication can still leave without observing the error.

## Repeat locally

From the repository root, run the focused routing suites in the pinned shell.

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'effect/testOnly spoonbill.effect.HubTerminalSpec spoonbill.effect.StreamRouting* spoonbill.effect.StreamBufferTerminalSpec spoonbill.effect.StreamOperatorOwnershipSpec'
```

Use `effect/test` for the whole module. The local experiments used direct
Scala 3.3.9 compilation and ScalaTest on JDK 21 with the project's test
classpath. A built-in Future exercised the callback pump. A composed
Future exercised the reader fiber.

| Experiment | Observation |
| --- | --- |
| Hold the read, detach, then fail it on `2124fe2a` | Both readers produced zero reports. Both regression cases failed. |
| Report unconditionally from every empty fanout router | Both controls for an independently owned router failed. The supplied callback was bypassed. |
| Invoke the fallback inside the monitor | A second thread could not check admission during the callback. The three-second guard expired. |
| Queue only the public hub's fallback | All 72 focused tests and all 304 tests in the effect module passed. |

After adding the routing model case, the pinned sbt run of `effect/test`,
`akka/test` and `pekko/test` passed. This checks both publisher adapters
against the same public hub change.
