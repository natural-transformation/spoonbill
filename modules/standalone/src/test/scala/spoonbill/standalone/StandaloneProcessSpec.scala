package spoonbill.standalone

import avocet.dsl.*
import avocet.dsl.html.{Html, body, p}
import java.io.File
import java.net.{InetSocketAddress, ServerSocket, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.channels.AsynchronousChannelGroup
import java.nio.file.{Files, Path}
import java.util.UUID
import java.util.concurrent.{Executors, ScheduledThreadPoolExecutor, ThreadFactory, TimeUnit}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{ExecutionContext, ExecutionContextExecutorService, Future, Promise}
import scala.util.Using
import spoonbill.effect.{Effect, Reporter}
import spoonbill.server.{ManagedSpoonbillService, PageStorage, SpoonbillServiceConfig}
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.StorageProtocol.{Limits, Millis}

final class StandaloneProcessSpec extends AnyFlatSpec with Matchers {
  // sbt loads the test and its dependencies outside java.class.path.
  private val workerClasspath = Seq(
    StandaloneProcessWorker.getClass, classOf[SpoonbillApp[Future, Array[Byte], Int, Unit]],
    SpoonbillServiceConfig.getClass, classOf[spoonbill.core.security.ViewKey], Effect.getClass,
    spoonbill.http.HttpServer.getClass, spoonbill.data.Bytes.getClass, spoonbill.web.PathAndQuery.getClass,
    avocet.Id.getClass, avocet.events.EventPhase.getClass, classOf[scala.Option[?]], classOf[scala.deriving.Mirror]
  ).map(c => Path.of(c.getProtectionDomain.getCodeSource.getLocation.toURI).toString)
    .distinct.mkString(File.pathSeparator)

  private def runChild(mode: String, status: Int = 1): String = {
    val log = Files.createTempFile("standalone-process-", ".log")
    try {
      val child = new ProcessBuilder(
        Path.of(sys.props("java.home"), "bin", "java").toString, "-Xmx128m", "-XX:ActiveProcessorCount=2",
        "-cp", workerClasspath, StandaloneProcessWorker.getClass.getName.stripSuffix("$"), mode
      ).redirectErrorStream(true).redirectOutput(log.toFile).start()
      try {
        val exited = child.waitFor(25, TimeUnit.SECONDS)
        val output = Files.readString(log)
        assert(exited, s"Child did not exit: $output")
        withClue(output)(child.exitValue() shouldBe status)
        output
      } finally {
        if (child.isAlive) child.destroyForcibly()
        child.waitFor(5, TimeUnit.SECONDS) shouldBe true
      }
    } finally Files.deleteIfExists(log)
  }

  "SpoonbillApp.main" should "exit with a failure after losing the lease of an attached view" in {
    val output = runChild("loss")
    output should include("View attached")
    output should include("Pages retired")
    output should include("Simulated lease loss")
    output should include("Application shutdown hook ran")
  }

  it should "retire pages and exit with a failure when the port is occupied" in {
    val output = runChild("occupied")
    output should include("Pages retired")
    output should include("java.net.BindException")
  }

  it should "exit with a failure when the effect runtime throws synchronously" in {
    runChild("runtime") should include("Failed to run the effect")
  }

  it should "report a missing class at startup and run application shutdown hooks" in {
    val output = runChild("missing")
    output should include("java.lang.NoClassDefFoundError: org/postgresql/Driver")
    output should include("Application shutdown hook ran")
  }

  it should "report an interruption returned as a failed effect" in {
    runChild("interrupted") should include("Effect returned an interruption")
  }

  it should "return normally after an orderly stop" in {
    val output = runChild("stop", status = 0)
    output should include("Pages retired")
    output should include("Returned from main")
  }

  "SpoonbillApp.runServer" should "serve after the caller's main returns and release the JVM on stop" in {
    val output = runChild("embedded", status = 0)
    output should include("Returned from main")
    output should include("Served after main returned")
    output should include("Pages retired")
  }
}

object StandaloneProcessWorker {
  def main(args: Array[String]): Unit = Using.resource(new ServerSocket()) { occupied =>
    val local = new InetSocketAddress("127.0.0.1", 0)
    val address = if (args.head == "occupied") {
      occupied.bind(local)
      occupied.getLocalSocketAddress
    } else local
    // Keep an application-owned non-daemon thread alive even on a runtime
    // failure. Returning from main or throwing an uncaught error cannot pass.
    val embedded = args.head == "embedded"
    val mainThread = Thread.currentThread()
    val daemons: ThreadFactory = task => { val thread = new Thread(task); thread.setDaemon(true); thread }
    val timer = new ScheduledThreadPoolExecutor(1)
    if (embedded) timer.setThreadFactory(daemons)
    timer.prestartCoreThread()
    Runtime.getRuntime.addShutdownHook(new Thread(() => println("Application shutdown hook ran")))
    val terminationSignal = Promise[Unit]()
    val reporter = new Reporter {
      export Reporter.PrintReporter.{debug, warning, error}
      def info(message: String): Unit = if (message.startsWith("Server started at ")) {
        val port = message.substring(message.lastIndexOf(':') + 1).toInt
        if (args.head == "stop") terminationSignal.success(())
        else if (embedded) timer.execute(() => {
          mainThread.join()
          // A real request after main returns. No browser view or scheduler
          // job can accidentally keep the process alive before this point.
          terminationSignal.complete(scala.util.Try {
            Using.resource(HttpClient.newHttpClient()) { client =>
              require(get(client, port, "/").body().contains("count 7"))
            }
            println("Served after main returned")
          })
        })
        else terminationSignal.completeWith(Future {
          attach(port)
          println("View attached")
          throw new IllegalStateException("Simulated lease loss")
        }(ExecutionContext.global))
      }
    }

    val customRuntime = Set("runtime", "interrupted", "missing")(args.head)
    given Effect[Future] = if (!customRuntime) Effect.futureEffect else new Effect[Future] {
      export Effect.futureEffect.{
        pure, delay, uncancelable, fail, unit, never, fromTry, promise, promiseF, flatMap,
        map, recover, recoverF, start, blocking, fork, sequence, runAsync, toFuture
      }
      def run[A](task: Future[A]): Either[Throwable, A] =
        if (args.head == "interrupted") Left(new InterruptedException("Effect returned an interruption"))
        else if (args.head == "missing") throw new NoClassDefFoundError("org/postgresql/Driver")
        else throw new IllegalStateException("Failed to run the effect")
    }

    val app = new SpoonbillApp[Future, Array[Byte], Int, Unit](address) {
      override implicit lazy val executionContext: ExecutionContextExecutorService =
        ExecutionContext.fromExecutorService(if (embedded) Executors.newCachedThreadPool(daemons) else Executors.newCachedThreadPool())
      private lazy val daemonChannels = AsynchronousChannelGroup.withThreadPool(executionContext)
      override def channelGroup: AsynchronousChannelGroup = if (embedded) daemonChannels else super.channelGroup
      val config: Future[SpoonbillServiceConfig[Future, Int, Unit]] =
        if (customRuntime) Future.never
        else Future.successful(SpoonbillServiceConfig[Future, Int, Unit](
          stateLoader = (_, _) => Future.successful(7),
          document = n => Html(body(p(s"count $n"))),
          reporter = reporter
        ))

      override protected def openPages(cfg: SpoonbillServiceConfig[Future, Int, Unit]) = {
        val limits = Limits(Millis(60000), Millis(30000), Millis(1000), Millis(5000), 1, 4, 4, 32, 8, 65536)
        val pages = PageStorage.inMemory[Future, Int](limits, Millis(5000), 4).open(cfg, timer)
        Some(new ManagedSpoonbillService[Future] {
          export pages.{service, started, isReady}
          val termination = Future.firstCompletedOf(List(pages.termination, terminationSignal.future))(ExecutionContext.parasitic)
          def close(): Unit = {
            pages.close()
            if (pages.termination.value.exists(_.isSuccess)) println("Pages retired")
          }
        })
      }
    }
    if (embedded) app.runServer() else app.main(Array.empty)
    println("Returned from main")
    if (args.head == "stop") {
      timer.shutdown()
      app.executionContext.shutdown()
    }
  }

  private def get(client: HttpClient, port: Int, path: String): HttpResponse[String] = {
    val request = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port$path"))
      .header("Cookie", "deviceId=process").timeout(java.time.Duration.ofSeconds(8)).build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofString())
    require(response.statusCode() == 200, s"HTTP ${response.statusCode()}")
    response
  }

  private def attach(port: Int): Unit = Using.resource(HttpClient.newHttpClient()) { client =>
    val html = get(client, port, "/").body()
    def field(name: String) = s"$name:'([^']+)'".r.findFirstMatchIn(html).get.group(1)
    val cursor = s"page=${UUID.randomUUID()}&seen=0&__spoonbill_render=${field("render")}"
    val first = get(client, port, s"/bridge/long-polling/${field("sid")}/subscribe?$cursor")
    require(first.headers().firstValue("spoonbill-frame").orElse("") == "1", "Expected the first view frame")
  }
}
