package spoonbill.effect.io

import _root_.zio.{Runtime, ZIO}
import java.io.{IOException, OutputStream}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.Await
import scala.concurrent.duration.DurationInt
import spoonbill.effect.{Effect, Stream}
import spoonbill.zio.Zio2Effect

final class FileWriteZioSpec extends AnyFlatSpec with Matchers {
  private final case class FileError(cause: Throwable)
  private type Write[A] = ZIO[Any, FileError, A]
  private given Effect[Write] = new Zio2Effect[Any, FileError](Runtime.default, FileError.apply, _.cause)

  private final class Output extends OutputStream {
    val writeError = new IOException("disk full")
    val closeError = new IOException("close failed")
    var closes     = 0
    def write(value: Int): Unit = throw writeError
    override def close(): Unit = {
      closes += 1
      throw closeError
    }
  }

  private def outcome(write: Write[Unit]): Either[FileError, Unit] =
    Await.result(Effect[Write].toFuture(write.either), 5.seconds)

  "FileIO.write on ZIO 2" should "report the typed close error at EOF" in {
    val out = new Output
    outcome(FileIO.writeTo(Stream.empty[Write, Array[Byte]])(out)) shouldBe Left(FileError(out.closeError))
    out.closes shouldBe 1
  }

  it should "preserve the typed write error when closing also fails" in {
    val out   = new Output
    val write = Stream(Array[Byte](1)).mat[Write]().flatMap(stream => FileIO.writeTo(stream)(out))
    outcome(write) shouldBe Left(FileError(out.writeError))
    out.closes shouldBe 1
  }
}
