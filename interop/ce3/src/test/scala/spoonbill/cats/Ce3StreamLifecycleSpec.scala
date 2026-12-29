package spoonbill.cats

import spoonbill.effect.scoped.NativeStreamContract

final class Ce3StreamLifecycleSpec
    extends NativeStreamContract[_root_.cats.effect.IO](Ce3StreamBackend(withDefaultRuntime))
