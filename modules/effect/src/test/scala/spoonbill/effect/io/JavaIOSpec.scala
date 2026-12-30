package spoonbill.effect.io

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, FilterInputStream, IOException, InputStream, SequenceInputStream}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.{GZIPInputStream, GZIPOutputStream}
import org.scalatest.flatspec.AsyncFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.effect.ReaderFiberFutureEffect

class JavaIOSpec extends AsyncFlatSpec with Matchers {

  final val inputStream1Length = 239978
  final val inputStream1       = new ByteArrayInputStream(Array.fill[Byte](inputStream1Length)(1))

  "JavaIO.fromInputStream" should "return exactly same bytes as contains in InputStream" in {
    JavaIO.fromInputStream(inputStream1).flatMap(_.fold(Array.empty[Byte])(_ ++ _)).map { bytes =>
      bytes.length shouldEqual inputStream1Length
    }
  }

  it should "keep reading a quiet input and cross the boundary between two parts" in {
    val quiet = new FilterInputStream(new ByteArrayInputStream(Array[Byte](1, 2, 3))) {
      override def available(): Int = 0
    }
    val joined = new SequenceInputStream(quiet, new ByteArrayInputStream(Array[Byte](4, 5)))
    for {
      stream <- JavaIO.fromInputStream[Future, Array[Byte]](joined, 2)
      chunks <- stream.fold(List.empty[List[Byte]])((acc, bytes) => acc :+ bytes.toList)
    } yield {
      chunks.flatten shouldBe List(1, 2, 3, 4, 5)
      all(chunks.map(_.size)) should (be > 0 and be <= 2)
    }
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
      for {
        stream <- JavaIO.fromInputStream[Future, Array[Byte]](source)
        first  <- stream.pull()
        _ = source.acknowledged = true
        end <- stream.pull()
      } yield {
        first.map(_.toList) shouldBe Some(List(25))
        end shouldBe None
      }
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
    for {
      stream <- JavaIO.fromInputStream[Future, Array[Byte]](input)
      pending = stream.pull()
      _ = returned.countDown()
      chunk <- pending
      end   <- stream.pull()
    } yield {
      chunk.map(_.toList) shouldBe Some(List(9))
      end shouldBe None
    }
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
    for {
      stream <- JavaIO.fromInputStream[Future, Array[Byte]](input)(using effect, summon)
      first  <- stream.pull()
      end    <- stream.pull()
    } yield {
      first.map(_.toList) shouldBe Some(List(1))
      end shouldBe None
      calls.get() shouldBe 2
    }
  }

  for (stage <- List("available", "read")) {
    it should s"fail and close the input if $stage cannot link a codec" in {
      val missing = new UnsatisfiedLinkError("codec unavailable")
      val closes  = new AtomicInteger
      val input = new InputStream {
        override def available(): Int = if (stage == "available") throw missing else 1
        override def read(): Int      = throw missing
        override def close(): Unit    = { closes.incrementAndGet(); () }
      }
      JavaIO.fromInputStream[Future, Array[Byte]](input).map { stream =>
        // A LinkageError escaping a Future worker can leave the pull pending forever.
        val failure = Await.result(stream.pull().failed, 3.seconds)
        failure shouldBe a[IOException]
        failure.getCause should be theSameInstanceAs missing
        closes.get() shouldBe 1
      }
    }
  }

  it should "publish each short read without filling the buffer or padding the last chunk" in {
    val source = new ByteArrayInputStream(Array[Byte](1, 2, 3)) {
      override def available(): Int = Int.MaxValue
      override def read(bytes: Array[Byte], offset: Int, length: Int): Int =
        super.read(bytes, offset, math.min(2, length))
    }
    for {
      stream <- JavaIO.fromInputStream[Future, Array[Byte]](source, 4)
      first  <- stream.pull()
      second <- stream.pull()
      end    <- stream.pull()
    } yield {
      first.map(_.toList) shouldBe Some(List(1, 2))
      second.map(_.toList) shouldBe Some(List(3))
      end shouldBe None
    }
  }

  it should "propagate a read failure after a quiet spell and close the input" in {
    val error = new IOException("lost connection")
    final class Broken extends InputStream {
      var closes = 0
      override def read(): Int = throw error
      override def close(): Unit = closes += 1
    }
    val source = new Broken
    JavaIO.fromInputStream[Future, Array[Byte]](source).flatMap(_.pull()).failed.map { failure =>
      failure should be theSameInstanceAs error
      source.closes shouldBe 1
    }
  }

  it should "fail a noncompliant read that makes no progress" in {
    val stalled = new InputStream {
      override def read(): Int = fail("unexpected single-byte read")
      override def read(bytes: Array[Byte], offset: Int, length: Int): Int = 0
    }
    recoverToSucceededIf[IOException](JavaIO.fromInputStream[Future, Array[Byte]](stalled).flatMap(_.pull()))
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
    recoverToSucceededIf[IOException](JavaIO.fromInputStream[Future, Array[Byte]](lying).flatMap(_.pull()))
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
    def chunks(size: Int) = JavaIO.fromInputStream[Future, Array[Byte]](gzip(), size)
      .flatMap(_.fold(Vector.empty[Array[Byte]])(_ :+ _))
    for {
      wide   <- chunks(8192 * 50)
      narrow <- chunks(100)
    } yield {
      wide.flatten shouldBe plain.toVector
      wide.map(_.length).max should be > 1
      all(wide.map(_.length)) should be <= 8192
      narrow.flatten shouldBe plain.toVector
      all(narrow.map(_.length)) should be <= 100
    }
  }
}
