package spoonbill.internal

import avocet.Id
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.data.{Bytes, BytesLike}
import spoonbill.effect.{Effect, Queue, Reporter, Stream}
import spoonbill.server.SessionAccessDenied
import spoonbill.internal.Frontend.OutputAdmission

/** The admission receiver gets the final immutable value, including values
  * produced after an awaited browser/stream operation. Preliminary checks do
  * not grant permission to emit a different future value.
  */
class ClusteredOutputAdmissionSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.global
  private given Effect[Future] = Effect.futureEffect
  private given Reporter = Reporter.PrintReporter
  private def await[A](value: Future[A]): A = Await.result(value, 5.seconds)

  private def browser(admission: OutputAdmission[Future]): Frontend[Future] =
    new Frontend[Future](Queue[Future, String]().stream, None,
      authorize = Some(() => Future.unit), outputAdmission = Some(admission))

  "Combined output admission" should "check the fixed output exactly once and deny a queued frame after takeover" in {
    val current = new AtomicBoolean(true)
    val checks = new AtomicInteger()
    val preliminary = new AtomicInteger()
    val fallback = new OutputAdmission[Future] {
      def apply[A](output: A): Future[A] = Future.failed(new AssertionError("Unexpected duplicate output admission"))
    }
    val frontend = new Frontend[Future](Queue[Future, String]().stream, None,
      authorize = Some(() => { preliminary.incrementAndGet(); Future.failed(new AssertionError("Unexpected preliminary check")) }),
      captureOutputAuthorization = Some(() => Future.successful(new Frontend.FusedOutputAuthorization[Future] {
        def apply(): Future[Unit] = { preliminary.incrementAndGet(); Future.failed(new AssertionError("Unexpected producer check")) }
        def apply[A](output: A): Future[A] = {
          checks.incrementAndGet()
          if (current.get()) Future.successful(output) else Future.failed(new SessionAccessDenied)
        }
      })), outputAdmission = Some(fallback))
    try {
      await(frontend.focus(Id("1")))
      checks.get() shouldBe 0 // Enqueueing is not an authority receipt.
      await(frontend.outgoingMessages.pull()).get should include("1")
      checks.get() shouldBe 1
      await(frontend.focus(Id("2")))
      current.set(false)
      intercept[SessionAccessDenied](await(frontend.outgoingMessages.pull()))
      checks.get() shouldBe 2
      preliminary.get() shouldBe 0
    } finally await(frontend.close())
  }

  "Clustered output" should "reject a completed frame when takeover wins after the preliminary checks" in {
    val entered = Promise[String]()
    val resume = Promise[Unit]()
    val current = new AtomicBoolean(true)
    val frontend = browser(new OutputAdmission[Future] {
      def apply[A](output: A): Future[A] = {
        entered.success(output.asInstanceOf[String])
        resume.future.flatMap(_ => if (current.get()) Future.successful(output) else Future.failed(new SessionAccessDenied))
      }
    })
    try {
      await(frontend.focus(Id("1")))
      val delivered = frontend.outgoingMessages.pull()
      await(entered.future) should include("1")
      delivered.isCompleted shouldBe false
      current.set(false)
      resume.success(())
      intercept[SessionAccessDenied](await(delivered))
    } finally await(frontend.close())
  }

  it should "return only the value admitted before takeover when its settlement response is delayed" in {
    val entered = Promise[String]()
    val acknowledged = Promise[Unit]()
    val current = new AtomicBoolean(true)
    val frontend = browser(new OutputAdmission[Future] {
      def apply[A](output: A): Future[A] = {
        if (!current.get()) Future.failed(new SessionAccessDenied)
        else {
          entered.success(output.asInstanceOf[String])
          acknowledged.future.map(_ => output)
        }
      }
    })
    try {
      await(frontend.focus(Id("1")))
      val delivered = frontend.outgoingMessages.pull()
      val admitted = await(entered.future)
      current.set(false)
      acknowledged.success(())
      await(delivered) shouldBe Some(admitted)
      await(frontend.focus(Id("2")))
      intercept[SessionAccessDenied](await(frontend.outgoingMessages.pull()))
    } finally await(frontend.close())
  }

  it should "fence a download chunk after its producer finishes" in {
    val current = new AtomicBoolean(true)
    val frontend = browser(new OutputAdmission[Future] {
      def apply[A](output: A): Future[A] =
        if (current.get()) Future.successful(output) else Future.failed(new SessionAccessDenied)
    })
    val chunks = Queue[Future, Bytes]()
    try {
      await(frontend.downloadFile("synthetic.txt", chunks.stream, None, "text/plain"))
      val frame = await(frontend.outgoingMessages.pull()).get
      val descriptor = "\"([^\"]+)\"".r.findFirstMatchIn(frame).get.group(1)
      val download = await(frontend.resolveFileDownload(descriptor)).get
      val pending = download.stream.pull()
      current.set(false)
      await(chunks.enqueue(Bytes.wrap("synthetic chunk".getBytes(java.nio.charset.StandardCharsets.UTF_8))))
      intercept[SessionAccessDenied](await(pending))
      intercept[SessionAccessDenied](await(frontend.focus(Id("1"))))
    } finally {
      await(frontend.close())
      await(chunks.close())
    }
  }

  private val allow = new OutputAdmission[Future] {
    def apply[A](value: A): Future[A] = Future.successful(value)
  }

  private def offer(frontend: Frontend[Future], source: Stream[Future, Bytes]): String = {
    await(frontend.downloadFile("report", source, None, "text/plain"))
    val frame = await(frontend.outgoingMessages.pull()).get
    "\"([^\"]+)\"".r.findFirstMatchIn(frame).get.group(1)
  }

  it should "claim a download exactly once when requests race before the first pull" in {
    val frontend = browser(allow)
    val chunks = Queue[Future, Bytes]()
    try {
      val id = offer(frontend, chunks.stream)
      val start = Promise[Unit]()
      val claims = List.fill(16)(start.future.flatMap(_ => frontend.resolveFileDownload(id)))
      start.success(())
      val winners = await(Future.sequence(claims)).flatten
      winners should have size 1
      await(winners.head.stream.cancel())
      await(chunks.cancelSignal)
    } finally await(frontend.close())
  }

  for (stage <- List("failed pull", "throwing pull", "conversion")) {
    it should s"keep the page and sibling downloads usable after a $stage" in {
      // Even if a source returns the same exception type as an admission
      // check, only the stage that failed determines who should close.
      val failure = new SessionAccessDenied
      val cancels = new AtomicInteger
      val release = Promise[Unit]()
      val broken = new Stream[Future, Bytes] {
        private var first = true
        def pull(): Future[Option[Bytes]] =
          if (first) { first = false; Future.successful(Some(Bytes.empty)) }
          else stage match {
            case "failed pull"   => Future.failed(failure)
            case "throwing pull" => throw failure
            case _ =>
              val bad = new BytesLike[Array[Byte]] {
                export BytesLike.ArrayBytesLikeInstance.{asArray as _, asHexString as _, as as _, *}
                def asArray(value: Array[Byte]): Array[Byte] = throw failure
              }
              Future.successful(Some(Bytes.wrap(Array[Byte](1))(using bad)))
          }
        def cancel(): Future[Unit] = { cancels.incrementAndGet(); release.future }
      }
      val frontend = browser(allow)
      try {
        val id = offer(frontend, broken)
        val sibling = offer(frontend, await(Stream(Bytes.empty).mat[Future]()))
        val body = await(frontend.resolveFileDownload(id)).get.stream
        await(body.pull()) shouldBe defined
        await(body.pull().failed) should be theSameInstanceAs failure
        await(frontend.resolveFileDownload(id)) shouldBe empty
        val released = body.cancel()
        released.isCompleted shouldBe false
        val other = await(frontend.resolveFileDownload(sibling)).get.stream
        await(other.pull()) shouldBe defined
        await(other.pull()) shouldBe empty
        await(frontend.focus(Id("1")))
        await(frontend.outgoingMessages.pull()) shouldBe defined
        release.success(())
        await(released)
        cancels.get() shouldBe 1
      } finally {
        release.trySuccess(())
        await(frontend.close())
      }
    }
  }

  for (duringAdmission <- List(false, true)) {
    it should s"refuse late bytes without closing the page on cancellation (admission started=$duringAdmission)" in {
      val checks = new AtomicInteger
      val admit = Promise[Unit]()
      val frontend = browser(new OutputAdmission[Future] {
        def apply[A](value: A): Future[A] = value match {
          case _: Bytes =>
            checks.incrementAndGet()
            if (duringAdmission) admit.future.map(_ => value)
            else Future.failed(new SessionAccessDenied)
          case _ => Future.successful(value)
        }
      })
      val late = Promise[Option[Bytes]]()
      val source = new Stream[Future, Bytes] {
        def pull(): Future[Option[Bytes]] = late.future
        def cancel(): Future[Unit] = Future.unit
      }
      try {
        val id = offer(frontend, source)
        val body = await(frontend.resolveFileDownload(id)).get.stream
        val reading = body.pull()
        if (duringAdmission) {
          late.success(Some(Bytes.empty))
          checks.get() shouldBe 1
        }
        await(body.cancel())
        if (duringAdmission) admit.success(()) else late.success(Some(Bytes.empty))
        await(reading.failed) shouldBe a[java.util.concurrent.CancellationException]
        checks.get() shouldBe (if (duringAdmission) 1 else 0)
        await(frontend.focus(Id("1")))
        await(frontend.outgoingMessages.pull()) shouldBe defined
      } finally await(frontend.close())
    }
  }

  it should "fence the page and cancel siblings when admitting a chunk throws synchronously" in {
    val denied = new IllegalStateException("admission")
    val frontend = browser(new OutputAdmission[Future] {
      def apply[A](value: A): Future[A] = value match {
        case _: Bytes => throw denied
        case _ => Future.successful(value)
      }
    })
    val chunks = Queue[Future, Bytes]()
    val other = Queue[Future, Bytes]()
    try {
      val id = offer(frontend, chunks.stream)
      offer(frontend, other.stream)
      val body = await(frontend.resolveFileDownload(id)).get.stream
      await(chunks.offer(Bytes.empty))
      await(body.pull().failed) should be theSameInstanceAs denied
      await(chunks.cancelSignal)
      await(other.cancelSignal)
      intercept[SessionAccessDenied](await(frontend.focus(Id("1"))))
    } finally await(frontend.close())
  }
}
