package spoonbill.zio

import _root_.zio.Runtime
import spoonbill.effect.scoped.NativeStreamContract

final class Zio1StreamLifecycleSpec
    extends NativeStreamContract[_root_.zio.Task](Zio1StreamBackend[Any](taskEffectInstance(Runtime.default)))
