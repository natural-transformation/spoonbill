package spoonbill.zio

import _root_.zio.Runtime
import spoonbill.effect.scoped.NativeStreamContract

final class Zio2StreamLifecycleSpec
    extends NativeStreamContract[_root_.zio.Task](Zio2StreamBackend[Any](taskEffectInstance(Runtime.default)))
