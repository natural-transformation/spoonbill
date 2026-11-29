// The input benchmark's access to the setup handoff, for a checkout from 12.0
// on. The handoff is private to spoonbill.standalone there, so it is opened in
// that package; the benchmark calls spoonbill.performance.SetupInputAccess,
// which is the same in both layouts. before-12/ has the same file for 11.x.
package spoonbill

import spoonbill.effect.{Effect, Stream}

package standalone {
  private[spoonbill] object SetupInputOpening {
    def coupled[F[_]: Effect, A](upstream: Stream[F, A])(await: F[Boolean] => Boolean): Stream[F, A] = {
      val input = new SetupInput(upstream)
      require(!await(input.couple()), "The handoff ended before it was coupled")
      input.stream
    }
  }
}

package performance {
  object SetupInputAccess {

    /** Opens a handoff of `upstream`, couples it, and returns the application's stream. */
    def coupled[F[_]: Effect, A](upstream: Stream[F, A])(await: F[Boolean] => Boolean): Stream[F, A] =
      spoonbill.standalone.SetupInputOpening.coupled(upstream)(await)
  }
}
