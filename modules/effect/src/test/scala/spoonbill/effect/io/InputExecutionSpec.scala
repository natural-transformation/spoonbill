package spoonbill.effect.io

import java.io.InputStream
import java.util.concurrent.{CountDownLatch, TimeUnit}
import org.scalatest.funsuite.AnyFunSuite
import scala.concurrent.{Await, Future}
import scala.concurrent.duration.*
import spoonbill.effect.Effect

final class InputExecutionSpec extends AnyFunSuite {
  private def withLoader[A](loader: ClassLoader)(run: => A): A = {
    val thread = Thread.currentThread()
    val previous = thread.getContextClassLoader
    thread.setContextClassLoader(loader)
    try run
    finally thread.setContextClassLoader(previous)
  }

  test("one worker uses each submission's loader and restores its own even after failure") {
    val tasks = new java.util.ArrayDeque[Runnable]()
    val readers = JavaIO.readerContext(task => tasks.addLast(task))
    val first = new ClassLoader() {}
    val second = new ClassLoader() {}
    val failure = new IllegalStateException("failed input")
    val worker = Thread.currentThread()
    val original = worker.getContextClassLoader
    withLoader(first) {
      readers.execute { () =>
        assert(worker.getContextClassLoader eq first)
        throw failure
      }
    }
    withLoader(second) {
      readers.execute { () =>
        assert(worker.getContextClassLoader eq second)
        worker.setContextClassLoader(null)
      }
    }
    try {
      assert(intercept[IllegalStateException](tasks.removeFirst().run()) eq failure)
      assert(worker.getContextClassLoader eq original)
      tasks.removeFirst().run()
      assert(worker.getContextClassLoader eq original)
    } finally worker.setContextClassLoader(original)
  }

  test("a read and the waiting Future continuation see the submitting application's loader") {
    val caller = new ClassLoader() {}
    val ready = new CountDownLatch(1)
    val input = new InputStream {
      def read(): Int = {
        assert(ready.await(5, TimeUnit.SECONDS))
        assert(Thread.currentThread().getContextClassLoader eq caller)
        7
      }
    }
    val stream = Await.result(JavaIO.fromInputStream[Future, Array[Byte]](input), 5.seconds)
    val result = withLoader(caller) {
      Effect.futureEffect.map(stream.pull()) { first =>
        assert(Thread.currentThread().getContextClassLoader eq caller)
        first.map(_.toList)
      }
    }
    ready.countDown()
    try assert(Await.result(result, 5.seconds).contains(List(7)))
    finally Await.result(stream.cancel(), 5.seconds)
  }
}
