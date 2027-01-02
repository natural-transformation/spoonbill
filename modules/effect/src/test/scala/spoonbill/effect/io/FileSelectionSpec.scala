package spoonbill.effect.io

import java.io.{BufferedReader, FileInputStream, FileNotFoundException, IOException, StringReader}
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

  for (change <- Seq("gone", "longer", "shorter", "same size", "rewrite", "truncated")) {
    test(s"both prepared readers fail at opening before any changed bytes escape ($change)") {
      withFile { path =>
        val streams = readers(path).map(await(_))
        change match {
          case "gone" => Files.delete(path)
          case "rewrite" => Files.writeString(path, "a different and longer file")
          case "truncated" => Files.writeString(path, "a")
          case _ => withFile { other =>
            Files.writeString(other, if (change == "longer") "replacement" else if (change == "same size") "other-file" else "new")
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

  for (size <- List(0, 1, 255, 256, 257, 409601)) {
    test(s"same-file append after preparation is visible from byte zero for an initial $size bytes") {
      withFile { path =>
        val before = "a" * size
        Files.writeString(path, before)
        val streams = readers(path).map(await(_))
        val download = await(FileIO.download[Future](path))
        Files.writeString(path, "b", StandardOpenOption.APPEND)
        for (stream <- streams :+ download.stream[Future]().map(_.asUtf8String))
          assert(await(stream.fold("")(_ + _)) == before + "b")
      }
    }
  }

  test("a changed old boundary refuses a larger rewrite even when its first bytes survive") {
    withFile { path =>
      val prefix = "p" * 999
      Files.writeString(path, prefix + "old")
      val source = await(FileIO.readBytes[Future, Bytes](path))
      Files.writeString(path, prefix + "new header")
      assert(await(source.pull().failed).isInstanceOf[StreamOpeningException])
    }
  }

  for (failRead <- List(false, true)) {
    test(s"the file closes on the terminal read without external cancellation (failure=$failRead)") {
      withFile { path =>
        val handle = scala.concurrent.Promise[FileInputStream]()
        val error = new IOException("read failed")
        val stream = FileSelection.prepare(path).stream[Future, Int] { input =>
          handle.success(input)
          () => if (failRead) throw error else None
        }
        if (failRead) assert(await(stream.pull().failed) eq error)
        else assert(await(stream.pull()).isEmpty)
        assert(!await(handle.future).getChannel.isOpen)
      }
    }
  }

  test("a later read failure cannot discard the lines already buffered") {
    withFile { path =>
      Using.resource(new FileInputStream(path.toFile)) { input =>
        val failure = new IOException("input failed")
        val reader = new BufferedReader(new StringReader("first\nsecond\n")) {
          override def ready(): Boolean = true
          override def readLine(): String = Option(super.readLine()).getOrElse(throw failure)
        }
        val lines = new FileLines[Future](input, reader, regular = true)
        assert(await(lines.pull()).contains("first"))
        assert(!input.getChannel.isOpen)
        assert(await(lines.pull()).contains("second"))
        assert(await(lines.pull().failed) eq failure)
      }
    }
  }

  test("a cancel wins over a line held in read-ahead") {
    withFile { path =>
      val lines = await(FileIO.readLines[Future](path))
      assert(await(lines.pull()).contains("alpha"))
      await(lines.cancel())
      assert(await(lines.pull().failed).isInstanceOf[CancellationException])
    }
  }

  test("a device reader never waits for a second line to return its first") {
    withFile { path =>
      Using.resource(new FileInputStream(path.toFile)) { input =>
        val reader = new BufferedReader(new StringReader("ready\n")) {
          override def readLine(): String = Option(super.readLine()).getOrElse(fail("unexpected read ahead"))
        }
        val lines = new FileLines[Future](input, reader, regular = false)
        assert(await(lines.pull()).contains("ready"))
        assert(input.getChannel.isOpen)
        await(lines.cancel())
        assert(!input.getChannel.isOpen)
      }
    }
  }

  test("a log can grow after the last available line and before the next pull") {
    withFile { path =>
      Files.writeString(path, "first\n")
      val stream = await(FileIO.readLines[Future](path))
      assert(await(stream.pull()).contains("first"))
      Files.writeString(path, "second\n", StandardOpenOption.APPEND)
      assert(await(stream.pull()).contains("second"))
      assert(await(stream.pull()).isEmpty)
    }
  }

  test("preparation refuses unreadable paths on systems enforcing POSIX permissions") {
    withFile { path =>
      import java.nio.file.attribute.PosixFilePermissions
      if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
        val original = Files.getPosixFilePermissions(path)
        try {
          Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("---------"))
          if (!Files.isReadable(path)) readers(path).foreach { result =>
            val error = await(result.failed)
            assert(error.isInstanceOf[FileNotFoundException] && error.getMessage.contains("Permission denied"))
          }
        } finally Files.setPosixFilePermissions(path, original)
      }
    }
  }
}
