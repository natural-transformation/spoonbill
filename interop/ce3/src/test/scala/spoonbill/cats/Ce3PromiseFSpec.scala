package spoonbill.cats

import _root_.cats.effect.IO
import spoonbill.effect.PromiseFContract

final class Ce3PromiseFSpec extends PromiseFContract[IO](Ce3StreamBackend(withDefaultRuntime))
