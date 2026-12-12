package spoonbill

import java.io.{File, NotSerializableException}
import java.nio.file.Files
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future}
import scala.concurrent.duration.*
import spoonbill.effect.Effect
import spoonbill.internal.DevMode
import spoonbill.state.StateStorage
import spoonbill.state.javaSerialization.*
import avocet.Id

/**
 * Development mode keeps a view's state and render in files. A file system may
 * fold case (macOS and Windows by default) and Windows drops a final period,
 * so two valid views must never map to names that such a system merges.
 */
class DevModeFileNamesSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future] = Effect.futureEffect
  private def await[A](value: Future[A]): A = Await.result(value, 5.seconds)

  // Each case uses a device id of its own, so its files are its own.
  private def views(sessions: String*): Seq[Qsid] = {
    val device = "dev-names-" + UUID.randomUUID().toString.take(8)
    sessions.map(session => Qsid.of(device, session))
  }

  private def withDevMode[A](test: => A): A =
    SystemPropertyFixture.withSystemProperty("spoonbill.dev", "true")(test)

  "Development mode" should "keep the states of views whose ids differ only in case apart" in withDevMode {
    val ids     = views("Case", "case", "CASE")
    val written = new StateStorage.DefaultStateStorage[Future, String](10)
    ids.foreach(id => await(written.create(id.deviceId, id.sessionId, id.sessionId.value)))
    ids.foreach(id => new File(DevMode.sessionsDirectory, DevMode.fileName(id.viewKey)).isDirectory shouldBe true)
    // A new storage has only the files, as after a restart.
    val read = new StateStorage.DefaultStateStorage[Future, String](10)
    try
      ids.foreach { id =>
        await(await(read.get(id.deviceId, id.sessionId)).read[String](Id.TopLevel)) shouldBe Some(id.sessionId.value)
      }
    finally ids.foreach(id => deleteSessionDirectory(id))
  }

  it should "keep the last saved state when the next state cannot be serialized" in withDevMode {
    val id      = views("failed-update").head
    val storage = new StateStorage.DefaultStateStorage[Future, String](10)
    try {
      val manager = await(storage.create(id.deviceId, id.sessionId, "saved"))
      intercept[NotSerializableException](await(manager.write(Id.TopLevel, new Object)))
      val restarted = new StateStorage.DefaultStateStorage[Future, String](10)
      val restored  = await(restarted.get(id.deviceId, id.sessionId))
      await(restored.read[String](Id.TopLevel)) shouldBe Some("saved")
    } finally deleteSessionDirectory(id)
  }

  it should "allow a retry when the first state cannot be serialized" in withDevMode {
    val id      = views("failed-create").head
    val storage = new StateStorage.DefaultStateStorage[Future, AnyRef](10)
    try {
      intercept[NotSerializableException](await(storage.create(id.deviceId, id.sessionId, new Object)))
      val retried = await(storage.create(id.deviceId, id.sessionId, "saved"))
      await(retried.read[String](Id.TopLevel)) shouldBe Some("saved")
    } finally deleteSessionDirectory(id)
  }

  it should "keep the render files of views whose ids differ only in case or a final period apart" in withDevMode {
    val ids   = views("Case", "case", "dot", "dot.", "dot..")
    val files = ids.map(id => new DevMode.ForRenderContext(id).file)
    try {
      Files.write(files.head.toPath, Array[Byte](1))
      Files.write(files(2).toPath, Array[Byte](2))
      new DevMode.ForRenderContext(ids(1)).saved shouldBe false
      new DevMode.ForRenderContext(ids(3)).saved shouldBe false
      new DevMode.ForRenderContext(ids(4)).saved shouldBe false
    } finally files.foreach(file => Files.deleteIfExists(file.toPath))
  }

  it should "name every file with 64 lowercase hex digits, so no system can merge or shorten two names" in {
    val ids   = views("Case", "case", "CASE", "dot", "dot.", "dot..", "~-_.") :+ Qsid.of("x" * 128, "y" * 60)
    val names = ids.map(id => DevMode.fileName(id.viewKey))
    names.foreach(name => name should fullyMatch regex "[0-9a-f]{64}")
    names.distinct.size shouldBe ids.size
    // The SHA-256 of the key "6,devicesession", as `shasum -a 256` prints it.
    DevMode.fileName(Qsid.of("device", "session").viewKey) shouldBe
      "9afb2dbf6da6ae967a3bdc3525715de794ba10c1336fe45d470aab2c5e634df7"
  }

  private def deleteSessionDirectory(id: Qsid): Unit = {
    val directory = new File(DevMode.sessionsDirectory, DevMode.fileName(id.viewKey))
    Option(directory.listFiles()).toSeq.flatten.foreach(file => Files.deleteIfExists(file.toPath))
    Files.deleteIfExists(directory.toPath)
  }
}
