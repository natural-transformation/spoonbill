package spoonbill.effect.io

import java.io.{ByteArrayInputStream, IOException, InputStream}
import java.util.concurrent.{CountDownLatch, Executors, FutureTask, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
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
    withLoader(null) {
      readers.execute { () => assert(worker.getContextClassLoader == null) }
    }
    try {
      assert(intercept[IllegalStateException](tasks.removeFirst().run()) eq failure)
      assert(worker.getContextClassLoader eq original)
      tasks.removeFirst().run()
      assert(worker.getContextClassLoader eq original)
      tasks.removeFirst().run()
      assert(worker.getContextClassLoader eq original)
    } finally worker.setContextClassLoader(original)
  }

  test("a reader started by an application holds the system loader between tasks") {
    val application = new ClassLoader() {}
    val pool = Executors.newSingleThreadExecutor(JavaIO.readerFactory)
    def observe() = new FutureTask[ClassLoader](() => Thread.currentThread().getContextClassLoader)
    try {
      val reading = observe()
      withLoader(application)(JavaIO.readerContext(pool).execute(reading))
      assert(reading.get(5, TimeUnit.SECONDS) eq application)
      // On the same worker, bypass the wrapper to see what the first task left behind.
      val idle = observe()
      pool.execute(idle)
      assert(idle.get(5, TimeUnit.SECONDS) eq ClassLoader.getSystemClassLoader)
    } finally pool.shutdown()
  }

  test("a new daemon reader starts without the caller's inheritable thread locals") {
    // A cached worker may predate the marker. Exercise the pool's factory directly.
    val local = new InheritableThreadLocal[String]
    local.set("caller")
    try {
      val observed = new FutureTask[String](() => local.get())
      val worker = JavaIO.readerFactory.newThread(observed)
      assert(worker.isDaemon)
      worker.start()
      assert(observed.get(5, TimeUnit.SECONDS) == null)
    } finally local.remove()
  }

  test("a waiting input leaves another reader free to finish an independent pull") {
    val started = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val waiting = new InputStream {
      def read(): Int = {
        started.countDown()
        assert(release.await(10, TimeUnit.SECONDS))
        -1
      }
    }
    def open(in: InputStream) = Await.result(JavaIO.fromInputStream[Future, Array[Byte]](in), 5.seconds)
    val slow = open(waiting)
    val fast = open(new ByteArrayInputStream(Array[Byte](9)))
    val pending = slow.pull()
    try {
      assert(started.await(5, TimeUnit.SECONDS))
      assert(Await.result(fast.pull(), 3.seconds).exists(_.toList == List(9)))
      assert(!pending.isCompleted)
    } finally {
      release.countDown()
      Await.result(fast.cancel(), 5.seconds)
    }
    assert(Await.result(pending, 5.seconds).isEmpty)
  }

  test("a read and the waiting Future continuation see the submitting application's loader") {
    val caller = new ClassLoader() {}
    val submitting = Thread.currentThread()
    val ready = new CountDownLatch(1)
    val input = new InputStream {
      def read(): Int = {
        assert(ready.await(5, TimeUnit.SECONDS))
        assert(Thread.currentThread() ne submitting)
        assert(Thread.currentThread().isDaemon)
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

  for (failAtEnd <- List(false, true)) {
    test(s"chained pulls, continuations and close keep the application loader (read failure=$failAtEnd)") {
      val application = new ClassLoader() {}
      def checkLoader(): Unit = assert(Thread.currentThread().getContextClassLoader eq application)
      val ready, lastReady = new CountDownLatch(1)
      val closes = new AtomicInteger
      val failure = new IOException("last read")
      val input = new InputStream {
        private var reads = 0
        def read(): Int = {
          assert(ready.await(5, TimeUnit.SECONDS))
          checkLoader()
          reads += 1
          if (reads <= 2) reads
          else {
            assert(lastReady.await(5, TimeUnit.SECONDS))
            if (failAtEnd) throw failure else -1
          }
        }
        override def close(): Unit = {
          checkLoader()
          closes.incrementAndGet()
        }
      }
      val stream = Await.result(JavaIO.fromInputStream[Future, Array[Byte]](input), 5.seconds)
      val F = Effect.futureEffect
      val result = withLoader(application) {
        F.flatMap(stream.pull()) { first =>
          checkLoader()
          assert(first.exists(_.toList == List(1)))
          F.flatMap(stream.pull()) { second =>
            checkLoader()
            assert(second.exists(_.toList == List(2)))
            // Hold the final read until its close and continuation are registered.
            try {
              val last = stream.pull()
              if (failAtEnd) F.map(last.failed) { error => checkLoader(); assert(error eq failure) }
              else F.map(last) { end => checkLoader(); assert(end.isEmpty) }
            } finally lastReady.countDown()
          }
        }
      }
      // The first continuation is now waiting, so it submits the next pull on a reader.
      ready.countDown()
      Await.result(result, 5.seconds)
      assert(closes.get() == 1)
    }
  }
}
