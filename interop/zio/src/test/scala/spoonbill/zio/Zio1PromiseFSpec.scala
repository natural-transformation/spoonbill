package spoonbill.zio

import _root_.zio.{Runtime, Task}
import spoonbill.effect.PromiseFContract

final class Zio1PromiseFSpec extends PromiseFContract[Task](Zio1StreamBackend[Any](taskEffectInstance(Runtime.default)))
