package spoonbill.effect.io

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, FilterInputStream, IOException, InputStream, SequenceInputStream}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.{GZIPInputStream, GZIPOutputStream}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.effect.ReaderFiberFutureEffect

class JavaIOSpec extends AnyFlatSpec with Matchers {

  // An escaped worker error can leave the Future pending indefinitely.
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)
  private def open(input: InputStream) = await(JavaIO.fromInputStream[Future, Array[Byte]](input))

  "JavaIO.fromInputStream" should "return exactly same bytes as contains in InputStream" in {
    val input = Array.fill[Byte](239978)(1)
    val stream = open(new ByteArrayInputStream(input))
    await(stream.fold(Array.empty[Byte])(_ ++ _)) shouldBe input
  }

  it should "keep reading a quiet input and cross the boundary between two parts" in {
    val quiet = new FilterInputStream(new ByteArrayInputStream(Array[Byte](1, 2, 3))) {
      override def available(): Int = 0
    }
    val joined = new SequenceInputStream(quiet, new ByteArrayInputStream(Array[Byte](4, 5)))
    val stream = await(JavaIO.fromInputStream[Future, Array[Byte]](joined, 2))
    val chunks = await(stream.fold(List.empty[List[Byte]])((acc, bytes) => acc :+ bytes.toList))
    chunks.flatten shouldBe List(1, 2, 3, 4, 5)
    all(chunks.map(_.size)) should (be > 0 and be <= 2)
  }

  for (hint <- List(0, 1)) {
    it should s"deliver the first byte before a producer needs its acknowledgment (available=$hint)" in {
      // InputStream's default bulk read calls read() in a loop.
      final class Exchange extends InputStream {
        private var first = true
        @volatile var acknowledged = false
        override def available(): Int = if (first) hint else 0
        override def read(): Int =
          if (first) { first = false; 25 }
          else if (acknowledged) -1
          else fail("read ahead before the consumer could acknowledge the first byte")
      }
      val source = new Exchange
      val stream = open(source)
      await(stream.pull()).map(_.toList) shouldBe Some(List(25))
      source.acknowledged = true
      await(stream.pull()) shouldBe None
    }
  }

  it should "return a Future before a waiting read can finish" in {
    val returned = new CountDownLatch(1)
    val input = new ByteArrayInputStream(Array[Byte](9)) {
      override def available(): Int = 0
      override def read(bytes: Array[Byte], offset: Int, length: Int): Int = {
        if (!returned.await(5, TimeUnit.SECONDS)) throw new IOException("pull blocked its caller")
        super.read(bytes, offset, length)
      }
    }
    val stream = open(input)
    val pending = stream.pull()
    returned.countDown()
    await(pending).map(_.toList) shouldBe Some(List(9))
    await(stream.pull()) shouldBe None
  }

  it should "keep blocking reads off the global execution context" in {
    val calls = new AtomicInteger
    val effect = new ReaderFiberFutureEffect {
      override def blocking[A](body: => A)(implicit ec: ExecutionContext): Future[A] = {
        assert(ec ne ExecutionContext.global)
        calls.incrementAndGet()
        super.blocking(body)
      }
    }
    val input = new ByteArrayInputStream(Array[Byte](1))
    val stream = await(JavaIO.fromInputStream[Future, Array[Byte]](input)(using effect, summon))
    await(stream.pull()).map(_.toList) shouldBe Some(List(1))
    await(stream.pull()) shouldBe None
    calls.get() shouldBe 2
  }

  for {
    stage <- List("available", "read", "close")
    error <- List(new UnsatisfiedLinkError("codec unavailable"), new StackOverflowError("nested input"))
  } {
    it should s"fail the pull if $stage throws ${error.getClass.getSimpleName}" in {
      val closes = new AtomicInteger
      val ready = new CountDownLatch(1)
      val input = new InputStream {
        override def available(): Int = {
          // Attach the EOF continuation before the worker calls close().
          assert(ready.await(5, TimeUnit.SECONDS))
          if (stage == "available") throw error else 1
        }
        override def read(): Int = if (stage == "read") throw error else -1
        override def close(): Unit = {
          closes.incrementAndGet()
          if (stage == "close") throw error
        }
      }
      val pull = open(input).pull()
      ready.countDown()
      val failure = await(pull.failed)
      failure shouldBe a[IOException]
      failure.getCause should be theSameInstanceAs error
      if (stage != "close") closes.get() shouldBe 1
    }
  }

  it should "keep the cause when a codec cannot link during cancellation" in {
    val missing = new NoClassDefFoundError("org/example/Codec")
    val input = new InputStream {
      def read(): Int = fail("unexpected read")
      override def close(): Unit = throw missing
    }
    val failure = await(open(input).cancel().failed)
    failure shouldBe a[IOException]
    failure.getCause should be theSameInstanceAs missing
  }

  it should "publish each short read without filling the buffer or padding the last chunk" in {
    val source = new ByteArrayInputStream(Array[Byte](1, 2, 3)) {
      override def available(): Int = Int.MaxValue
      override def read(bytes: Array[Byte], offset: Int, length: Int): Int =
        super.read(bytes, offset, math.min(2, length))
    }
    val stream = await(JavaIO.fromInputStream[Future, Array[Byte]](source, 4))
    await(stream.pull()).map(_.toList) shouldBe Some(List(1, 2))
    await(stream.pull()).map(_.toList) shouldBe Some(List(3))
    await(stream.pull()) shouldBe None
  }

  it should "propagate a read failure after a quiet spell and close the input" in {
    val error = new IOException("lost connection")
    final class Broken extends InputStream {
      var closes = 0
      override def read(): Int = throw error
      override def close(): Unit = closes += 1
    }
    val source = new Broken
    await(open(source).pull().failed) should be theSameInstanceAs error
    source.closes shouldBe 1
  }

  it should "fail a noncompliant read that makes no progress" in {
    val stalled = new InputStream {
      override def read(): Int = fail("unexpected single-byte read")
      override def read(bytes: Array[Byte], offset: Int, length: Int): Int = 0
    }
    await(open(stalled).pull().failed) shouldBe a[IOException]
  }

  it should "reject a zero or negative chunk size before taking ownership" in {
    val source = new ByteArrayInputStream(Array[Byte](1)) {
      override def close(): Unit = fail("invalid settings transferred ownership")
    }
    for (size <- List(0, -1)) {
      intercept[IllegalArgumentException](JavaIO.fromInputStream[Future, Array[Byte]](source, size))
    }
    source.read() shouldBe 1
  }

  it should "fail a read that reports more bytes than its buffer holds" in {
    val lying = new InputStream {
      override def available(): Int = 4
      override def read(): Int = fail("unexpected single-byte read")
      override def read(bytes: Array[Byte], offset: Int, length: Int): Int = length + 1
    }
    await(open(lying).pull().failed) shouldBe a[IOException]
  }

  it should "read an inflater input in chunks of many bytes that stay within the chunk size" in {
    val plain = Array.tabulate[Byte](20000)(i => (i % 7).toByte)
    def gzip(): InputStream = {
      val packed = new ByteArrayOutputStream
      val out = new GZIPOutputStream(packed)
      try out.write(plain)
      finally out.close()
      new GZIPInputStream(new ByteArrayInputStream(packed.toByteArray))
    }
    def chunks(size: Int) = {
      val stream = await(JavaIO.fromInputStream[Future, Array[Byte]](gzip(), size))
      await(stream.fold(Vector.empty[Array[Byte]])(_ :+ _))
    }
    val wide = chunks(8192 * 50)
    val narrow = chunks(100)
    wide.flatten shouldBe plain.toVector
    wide.map(_.length).max should be > 1
    all(wide.map(_.length)) should be <= 8192
    narrow.flatten shouldBe plain.toVector
    all(narrow.map(_.length)) should be <= 100
  }
}
