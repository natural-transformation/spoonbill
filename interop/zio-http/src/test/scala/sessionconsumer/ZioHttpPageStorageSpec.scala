package sessionconsumer

import avocet.dsl.*
import avocet.dsl.html.{Html, body, p}
import java.util.concurrent.ScheduledThreadPoolExecutor
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.ExecutionContext
import spoonbill.server.{PageStorage, SpoonbillServiceConfig}
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.StorageProtocol.{Limits, Millis}
import spoonbill.zio.Zio2Effect
import spoonbill.zio.http.ZioHttpSpoonbill
import zio.{Duration, Runtime, Task, Unsafe, ZIO}
import zio.http.{Path, Request, Status, URL}

final class ZioHttpPageStorageSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.global
  private given Zio2Effect[Any, Throwable] = new Zio2Effect(Runtime.default, identity, identity)

  "An application scope" should "return the registration slot and leave the borrowed timer available" in {
    val config = SpoonbillServiceConfig[Task, Int, Unit](
      stateLoader = (_, _) => ZIO.succeed(7),
      document = state => Html(body(p(s"count $state")))
    )
    val limits = Limits(Millis(120000), Millis(30000), Millis(1000), Millis(5000), 1, 4, 4, 32, 8, 65536)
    val storage = PageStorage.inMemory[Task, Int](limits, Millis(60000), sweepLimit = 4)
    val timer = new ScheduledThreadPoolExecutor(1)
    timer.setRemoveOnCancelPolicy(true)
    try {
      val acquire = new ZioHttpSpoonbill[Any].managedService(config)(storage.open(_, timer))
      val run = ZIO.scoped {
        for {
          handle <- acquire
          response <- handle.routes.toHandler.runZIO(Request.get(URL(Path.root)))
          html <- response.body.asString
          _ <- ZIO.attempt {
            response.status shouldBe Status.Ok
            html should include("count 7")
            html should include(",render:'")
          }
        } yield handle
      }.flatMap(_.awaitTermination)
      val replay = (run *> run).timeoutFail(new RuntimeException("Scope did not close"))(Duration.fromSeconds(15))
      Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.run(replay).getOrThrowFiberFailure())
      timer.isShutdown shouldBe false
      timer.getQueue.isEmpty shouldBe true
    } finally timer.shutdownNow()
  }
}
