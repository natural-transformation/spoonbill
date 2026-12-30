package spoonbill.effect.scoped

import org.scalatest.flatspec.AnyFlatSpec

final class StreamApiSpec extends AnyFlatSpec {
  "A resource plan" should "defer even the construction of its acquisition effect" in {
    val plan = Stream.resource[Option, Int] { _ =>
      fail("opened while composing")
    }
    val mapped = plan.evalMap(n => Some(n + 1))
    assert(mapped.isInstanceOf[Stream.Evaluate[?, ?, ?]])
    assertCompiles("""
      import spoonbill.effect.scoped.*
      def rows[F[_]](fresh: () => F[Input[F, Int]]) =
        Stream.resource[F, Int](opening => opening.acquire(fresh())(_.close()))
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.scoped.*
      def unsafe[F[_]](raw: F[Cursor[F, Int]]) = Stream.resource[F, Int](raw)
    """)
  }

  it should "keep an enclosing resource and scoped callbacks inert until execution" in {
    val session = Resource[Option, Int](_ => fail("opened"), _ => fail("interrupted"), _ => fail("closed"))
    val plan = Stream.using[Option, Int, Int](session)(_ => fail("entered the session"))
    val nested = plan.evalMapScoped[Int]((_, _) => fail("entered the step"))
    assert(plan.isInstanceOf[Stream.Using[?, ?, ?]])
    assert(nested.isInstanceOf[Stream.EvaluateScoped[?, ?, ?]])
    assertCompiles("""
      import spoonbill.effect.scoped.*
      trait Session
      def report[F[_]](open: Resource[F, Session], rows: Session => Stream[F, Int]) =
        Stream.using(open)(session => rows(session).evalMapScoped { (scope, n) =>
          scope.use(rows(session))(_.fold(n)(_ + _))
        })
    """)
  }

  "A live input" should "be offered by its scope and claimed through ordinary operators" in {
    assertCompiles("""
      import spoonbill.effect.scoped.*
      def consume[F[_]](scope: Scope[F], input: Resource[F, Input[F, String]], encode: Int => F[Long]) =
        scope.effect.flatMap(scope.offer(input)) { offer =>
          scope.use(offer.stream.map(_.length).evalMap(encode))(_.pull())
        }
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.scoped.*
      new OneShot[Option, String] {}
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.scoped.*
      def bad[F[_]](offer: OneShot[F, Int], scope: Scope[F]) = offer.claimIn(scope)
    """)
  }

  "A queue and a hub" should "require live handles and a positive buffer capacity" in {
    assert(Capacity.from(1).exists(_.value == 1))
    assert(Capacity.from(0).isEmpty && Capacity.from(-1).isEmpty)
    assertCompiles("""
      import spoonbill.effect.scoped.*
      def attach[F[_]](scope: Scope[F], limit: Capacity) =
        scope.effect.flatMap(scope.queue[Int](limit)) { queue =>
          scope.effect.flatMap(scope.hub(queue.stream, limit))(hub => scope.open(hub.subscribe))
        }
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.scoped.*
      new Hub[Option, Int] {}
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.scoped.*
      new Queue[Option, Int] {
        def offer(value: Int) = Some(true)
        def stop() = Some(())
      }
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.scoped.*
      def bad[F[_]](scope: Scope[F]) = scope.queue[Int](Width.one)
    """)
  }

  "An existing scope" should "support early release and generic sink resources without giving a cursor ownership" in {
    assertCompiles("""
      import spoonbill.effect.scoped.*
      def first[F[_], A](scope: Scope[F], input: OneShot[F, A]) =
        scope.use(input.stream)(cursor => cursor.pull())
      def copy[F[_]](scope: Scope[F], input: OneShot[F, String], sink: Resource[F, Sink[F, String]]) =
        Example.copy(scope, input, sink)
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.scoped.*
      def bad[F[_]](scope: Scope[F], input: OneShot[F, Int], sink: Resource[F, Int => F[Unit]]) =
        scope.transfer(input.stream, sink)
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.scoped.*
      def bad[F[_]](cursor: Cursor[F, Int]) = cursor.requestStop()
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.scoped.*
      def bad[F[_]](cursor: Cursor[F, Int], file: Resource[F, Int], f: Int => F[Unit]) =
        cursor.useResource(file)(f)
    """)
  }

  "A backend wrapper" should "have to implement failure observation" in {
    assertDoesNotCompile("""
      import spoonbill.effect.scoped.*
      def wrap[F[_]](delegate: StreamBackend[F]): StreamBackend[F] =
        new StreamBackend[F](delegate.effect) {
          export delegate.{handoff, inline, run}
        }
    """)
  }

  "The shared interpreter" should "bind an external backend to its selected effect with one runtime given" in {
    assertCompiles("""
      import spoonbill.effect.scoped.*
      def run[F[_]](plan: Stream[F, Int], core: StreamInterpreter, adapter: StreamBackend[F]): F[Int] = {
        val wrapped = new StreamBackend[F](adapter.effect) {
          override def observeFailure[A](task: F[A])(record: Throwable => Unit) =
            adapter.observeFailure(task)(record)
          def run[A](task: => F[Unit], answer: => F[A])(exited: TaskExit => Unit): F[A] =
            adapter.run(task, answer)(exited)
          def inline[A](task: => F[Unit], answer: => F[A])(exited: TaskExit => Unit): F[A] =
            adapter.inline(task, answer)(exited)
          def handoff[A](create: => F[A])(commit: A => Unit, rollback: A => F[Unit]): F[Unit] =
            adapter.handoff(create)(commit, rollback)
        }
        given StreamRuntime[F] = core.bind(wrapped)
        assert(summon[StreamRuntime[F]].effect eq adapter.effect)
        plan.fold(0)(_ + _)
      }
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.Effect
      import spoonbill.effect.scoped.*
      def unsupported[F[_]: Effect](plan: Stream[F, Int]) = plan.fold(0)(_ + _)
    """)
  }
}
