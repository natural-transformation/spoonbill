# Reviewing empty byte formatting

Follow [`Bytes.toString`](../modules/bytes/src/main/scala/spoonbill/data/Bytes.scala)
to [`BytesLike.asHexString`](../modules/bytes/src/main/scala/spoonbill/data/BytesLike.scala).
The formatter used to remove a trailing space even when it had written
nothing. It now writes a separator only between bytes.

Check that zero bytes render as `Bytes()`, a single five renders as
`Bytes(05)`, and signed bytes still render as two lowercase hex digits.
The [regression suite](../modules/bytes/src/test/scala/spoonbill/data/BytesDisplaySpec.scala)
failed on `a9800015` with a `StringIndexOutOfBoundsException` at index
`-1`. Its nonempty control passed on that revision. Both cases passed
after the change.

```sh
git diff origin/main...HEAD -- modules/bytes
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false 'bytes/testOnly spoonbill.data.BytesDisplaySpec'
```
