package spoonbill.zio

import _root_.zio.{Runtime, Task}
import spoonbill.effect.PromiseFContract

final class Zio2PromiseFSpec extends PromiseFContract[Task](Zio2StreamBackend[Any](taskEffectInstance(Runtime.default)))
