package spoonbill.effect.proposal

import org.scalatest.flatspec.AnyFlatSpec

final class StreamApiSpec extends AnyFlatSpec {
  "A resource plan" should "defer even the construction of its acquisition effect" in {
    val plan = Stream.resource[Option, Int] { _ =>
      fail("opened while composing")
    }
    val mapped = plan.evalMap(n => Some(n + 1))
    assert(mapped.isInstanceOf[Stream.Evaluate[?, ?, ?]])
    assertCompiles("""
      import spoonbill.effect.proposal.*
      def rows[F[_]](fresh: () => F[Input[F, Int]]) =
        Stream.resource[F, Int](opening => opening.acquire(fresh())(_.close()))
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.proposal.*
      def unsafe[F[_]](raw: F[Cursor[F, Int]]) = Stream.resource[F, Int](raw)
    """)
  }

  "One live offer" should "give every transformation a plan that claims the same offer on opening" in {
    val offer = new OneShot[Option, String] {}
    val first = offer.stream
    val again = offer.stream
    assert(first == Stream.Claim(offer) && again == Stream.Claim(offer))
    assertCompiles("""
      import spoonbill.effect.proposal.*
      def body[F[_]](in: OneShot[F, String], encode: Int => F[Long]): Stream[F, Long] =
        in.stream.map(_.length).evalMap(encode)
    """)
    val transformed = first.map(_.length).flatMap(_ => again)
    assert(transformed.isInstanceOf[Stream.Interleave[?, ?, ?]])
    assertDoesNotCompile("""
      import spoonbill.effect.proposal.*
      def bad[F[_]](offer: OneShot[F, Int], scope: Scope[F]) = offer.claimIn(scope)
    """)
  }

  "An existing scope" should "support early release and generic sink resources without giving a cursor ownership" in {
    assertCompiles("""
      import spoonbill.effect.proposal.*
      def first[F[_], A](scope: Scope[F], input: OneShot[F, A]) =
        scope.use(input.stream)(cursor => cursor.pull())
      def copy[F[_]](scope: Scope[F], input: OneShot[F, String], sink: Resource[F, String => F[Unit]]) =
        Example.copy(scope, input, sink)
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.proposal.*
      def bad[F[_]](cursor: Cursor[F, Int]) = cursor.requestStop()
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.proposal.*
      def bad[F[_]](cursor: Cursor[F, Int], file: Resource[F, Int], f: Int => F[Unit]) =
        cursor.useResource(file)(f)
    """)
  }

  "A runtime" should "accept an external adapter for exactly the selected effect" in {
    assertCompiles("""
      import spoonbill.effect.Effect
      import spoonbill.effect.proposal.*
      def run[F[_]](plan: Stream[F, Int], root: [R] => (Scope[F] => F[R]) => F[R])(using chosen: Effect[F]) = {
        given StreamRuntime[F, chosen.type] with {
          val effect: chosen.type = chosen
          def scoped[R](consume: Scope[F] => F[R]): F[R] = root[R](consume)
        }
        Scope.scoped[F, Int](scope => scope.use(plan)(_.fold(0)(_ + _)))
      }
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.Effect
      import spoonbill.effect.proposal.*
      def wrong[F[_]](plan: Stream[F, Int], other: Effect[F])(using chosen: Effect[F])(using
        StreamRuntime[F, other.type]
      ): F[Int] = plan.fold(0)(_ + _)
    """)
  }
}
