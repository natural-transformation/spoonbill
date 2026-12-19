package spoonbill.state.ownership.jdbc

import avocet.Id
import java.io.File
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.Qsid
import spoonbill.core.security.ViewKey
import spoonbill.effect.Effect
import spoonbill.state.ownership.StorageProtocol
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*
import StorageProtocol.Retention.*

final class PostgresStateProcessSpec extends AnyFlatSpec with Matchers {
  // sbt's JVM classpath does not include its test classloader's resolved artifacts.
  private def workerClasspath: String = Seq(
    PostgresStateWorker.getClass, PostgresStateRepository.getClass, StorageProtocol.getClass,
    classOf[ViewKey], Effect.getClass, Id.getClass, classOf[org.postgresql.Driver],
    classOf[scala.Option[?]], classOf[scala.deriving.Mirror]
  ).map(c => Path.of(c.getProtectionDomain.getCodeSource.getLocation.toURI).toString)
    .distinct.mkString(File.pathSeparator)

  "Two JVMs" should "retain a write with a lost reply and fence the next write after recovery" in {
    Using.resource(new StateDatabase()) { db =>
      val limits = Limits(Millis(10), Millis(5), Millis(30), Millis(60), 1, 1, 1, 16, 1, 64)
      val store = PostgresStateRepository.create(db.source, limits)
      val repo = PostgresStateRepository.open(db.source, store)
      def queue(command: Command): OperationId = repo.admit(command).fold(e => fail(e.toString), identity)
      def send(command: Command): Result = repo.commit(queue(command))

      val lease = send(Register(InstanceId(UUID.randomUUID()))).asInstanceOf[Registered].lease
      val token = send(Reserve(lease, Qsid.of("device", "page").viewKey)).asInstanceOf[Reserved].render
      send(Publish(token, Vector[Byte](1), Millis(5))) shouldBe Published(token.page)
      val claim = send(Claim(lease, token.page, Discard)).asInstanceOf[Claimed]
      val edit = Vector[Byte](2)
      val first = queue(Write(claim.owner, claim.revision, Id.TopLevel, edit))
      val late = queue(Write(claim.owner, claim.revision + 1, Id.TopLevel, Vector[Byte](3)))
      val worker = new ProcessBuilder(
        Path.of(sys.props("java.home"), "bin", "java").toString, "-Xmx128m", "-XX:ActiveProcessorCount=2",
        "-cp", workerClasspath, PostgresStateWorker.getClass.getName.stripSuffix("$"),
        db.schema, store.value.toString, first.value.toString, late.value.toString
      ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
      try {
        // The worker never sends the first result. Only the durable receipt can reveal the commit.
        val deadline = 20.seconds.fromNow
        val answer = Iterator.continually(repo.resolve(first))
          .takeWhile(_ => worker.isAlive && deadline.hasTimeLeft()).find(_ != Pending)
        answer shouldBe Some(Changed(claim.revision + 1))
        repo.resolve(late) shouldBe Pending
        send(Release(claim.owner, KeepFor(Millis(5)))) shouldBe Released
        val next = send(Recover(lease, token.page, Discard)).asInstanceOf[Claimed]
        Using.resource(worker.getOutputStream)(_.write(1))
        worker.waitFor(20, TimeUnit.SECONDS) shouldBe true
        worker.exitValue() shouldBe 0
        repo.resolve(late) shouldBe Rejected(Rejection.Lost)
        repo.commit(first) shouldBe Changed(claim.revision + 1)
        repo.read(next.owner, None) shouldBe ReadResult.Snapshot(next.revision, Map(Id.TopLevel -> edit))
      } finally {
        if (worker.isAlive) worker.destroyForcibly()
        worker.waitFor(5, TimeUnit.SECONDS) shouldBe true
      }
    }
  }
}

object PostgresStateWorker {
  def main(args: Array[String]): Unit = {
    val store = StoreId(UUID.fromString(args(1)))
    val repo = PostgresStateRepository.open(StateDatabase.source(args(0)), store)
    repo.commit(OperationId(store, args(2).toLong))
    require(System.in.read() == 1, "Parent stopped before recovery")
    require(repo.commit(OperationId(store, args(3).toLong)) == Rejected(Rejection.Lost))
  }
}
