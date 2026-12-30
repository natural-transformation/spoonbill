package spoonbill.effect.io

import java.io.{ByteArrayInputStream, FilterInputStream, IOException, InputStream, SequenceInputStream}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import org.scalatest.flatspec.AsyncFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.Future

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
    } yield chunks shouldBe List(List(1, 2), List(3), List(4, 5))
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
}
