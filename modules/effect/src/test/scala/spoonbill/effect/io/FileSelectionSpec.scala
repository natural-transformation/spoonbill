package spoonbill.effect.io

import java.io.{FileNotFoundException, IOException}
import java.net.URI
import java.nio.file.{FileSystems, Files, Path, StandardCopyOption, StandardOpenOption}
import java.util.concurrent.CancellationException
import org.scalatest.funsuite.AnyFunSuite
import scala.concurrent.{Await, Future}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, StreamOpeningException}

final class FileSelectionSpec extends AnyFunSuite {
  private def await[A](f: Future[A]): A = Await.result(f, 5.seconds)
  private def withFile(test: Path => Unit): Unit = {
    val path = Files.createTempFile("download", ".txt")
    try test(Files.writeString(path, "alpha\nbeta"))
    finally Files.deleteIfExists(path)
  }

  private def readers(path: Path) = List(
    FileIO.readBytes[Future, Bytes](path).map(_.map(_.asUtf8String))(scala.concurrent.ExecutionContext.parasitic),
    FileIO.readLines[Future](path)
  )

  test("a refused path fails the effect before a route returns a stream") {
    withFile { path =>
      Files.delete(path)
      for ((refused, reason) <- List(path -> "No such file", path.getParent -> "Is a directory"))
        readers(refused).foreach { result =>
          val error = await(result.failed)
          assert(error.isInstanceOf[FileNotFoundException])
          assert(error.getMessage.contains(refused.toString) && error.getMessage.contains(reason))
        }
      Using.resource(FileSystems.newFileSystem(URI.create("jar:" + path.toUri), java.util.Map.of("create", "true"))) { fs =>
        readers(fs.getPath("/file")).foreach(f => assert(await(f.failed).isInstanceOf[UnsupportedOperationException]))
      }
    }
  }

  test("cancel before first pull never tries to open a vanished file") {
    withFile { path =>
      val streams = readers(path).map(await(_))
      Files.delete(path)
      streams.foreach { stream =>
        await(stream.cancel())
        assert(await(stream.pull().failed).isInstanceOf[CancellationException])
      }
    }
  }

  for (change <- Seq("gone", "longer", "shorter", "grown")) {
    test(s"both prepared readers fail at opening before any changed bytes escape ($change)") {
      withFile { path =>
        val streams = readers(path).map(await(_))
        change match {
          case "gone" => Files.delete(path)
          case "grown" => Files.writeString(path, "!", StandardOpenOption.APPEND)
          case _ => withFile { other =>
            Files.writeString(other, if (change == "longer") "replacement" else "new")
            Files.move(other, path, StandardCopyOption.REPLACE_EXISTING)
          }
        }
        streams.foreach { stream =>
          val failure = await(stream.pull().failed)
          assert(failure.isInstanceOf[StreamOpeningException])
          assert(failure.getMessage.contains(path.toString))
          assert(await(stream.pull().failed) eq failure)
          await(stream.cancel())
        }
      }
    }
  }

  test("selection releases the opened file even if constructing the reader fails on its worker") {
    withFile { path =>
      val opened = scala.concurrent.Promise[java.io.FileInputStream]()
      val failure = new UnsatisfiedLinkError("missing")
      val source = FileSelection.prepare(path).stream[Future, String] { input =>
        opened.success(input)
        throw failure
      }
      val error = await(source.pull().failed)
      assert(error.getCause.getCause eq failure)
      assert(!await(opened.future).getChannel.isOpen)
    }
  }

  test("a throwing Future hook cannot interrupt ownership after opening") {
    withFile { path =>
      val refuse = new java.util.concurrent.atomic.AtomicBoolean(false)
      val failure = new IllegalStateException("before operation")
      given Effect[Future] = Effect.future(Effect.FutureInstrumentation(continuation = Some(() =>
        if (refuse.get()) throw failure
      )))
      val handle = scala.concurrent.Promise[java.io.FileInputStream]()
      val source = FileSelection.prepare(path).stream[Future, Int] { input =>
        handle.success(input)
        refuse.set(true)
        () => Some(input.read())
      }
      assert(await(source.pull()).contains('a'.toInt))
      await(source.cancel())
      await(source.cancel())
      assert(!await(handle.future).getChannel.isOpen)
      assert(await(FileIO.readBytes[Future, Bytes](path).failed) eq failure)
    }
  }

  test("a snapshot outlives replacements, in-place writes, deletion and mutation of a delivered chunk") {
    withFile { path =>
      assert(await(FileIO.download[Future](path)).length.isEmpty)
      val payload = Array.tabulate[Byte](500000)(_.toByte)
      Files.write(path, payload)
      val selection = await(FileIO.snapshot[Future](path, payload.length))
      assert(selection.length.contains(payload.length.toLong))
      Files.writeString(path, "rewrite")
      withFile(other => Files.move(other, path, StandardCopyOption.REPLACE_EXISTING))
      Files.delete(path)
      val first = selection.stream[Future]()
      await(first.pull()).get.asArray(0) = 99
      await(first.cancel())
      assert(await(selection.stream[Future]().fold(Bytes.empty)(_ ++ _)).asArray.sameElements(payload))
    }
  }

  test("capture rejects overflow instead of retaining a prefix and permits an empty snapshot") {
    withFile { file =>
      assert(await(FileIO.snapshot[Future](file, 9).failed).isInstanceOf[IOException])
      assert(await(FileIO.snapshot[Future](file, -1).failed).isInstanceOf[IllegalArgumentException])
      Files.write(file, Array.emptyByteArray)
      val snapshot = await(FileIO.snapshot[Future](file, 0))
      assert(snapshot.length.contains(0L))
      assert(await(snapshot.stream[Future]().pull()).isEmpty)
    }
  }
}
