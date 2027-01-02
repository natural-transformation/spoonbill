package spoonbill.internal

import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Queue, Reporter, Stream}
import spoonbill.internal.Frontend.OutputAdmission
import spoonbill.server.SessionAccessDenied
import spoonbill.state.ownership.{StateRepository, StorageProtocol}

final class FrontendDownloadOwnershipSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future]   = Effect.futureEffect
  private given Reporter         = Reporter.PrintReporter
  private given ExecutionContext = ExecutionContext.parasitic
  private def await[A](future: Future[A]): A = Await.result(future, 3.seconds)

  private def browser(check: => Future[Unit] = Future.unit, admit: Option[OutputAdmission[Future]] = None) =
    new Frontend[Future](Queue[Future, String]().stream, None,
      beforeUserCallback = Some(() => check), outputAdmission = admit)

  private final class Source(
    next: => Future[Option[Bytes]] = Future.successful(Some(Bytes.empty)),
    release: => Future[Unit] = Future.unit
  ) extends Stream[Future, Bytes] {
    val pulls   = new AtomicInteger
    val cancels = new AtomicInteger
    def pull(): Future[Option[Bytes]] = { pulls.incrementAndGet(); next }
    private val canceled = Promise[Unit]()
    def cancel(): Future[Unit] = {
      cancels.incrementAndGet()
      canceled.trySuccess(())
      release
    }
    def checkCanceled(): Unit = {
      await(canceled.future)
      cancels.get() shouldBe 1
    }
  }

  private def offer(page: Frontend[Future], source: Stream[Future, Bytes]): String = {
    await(page.downloadFile("report", source, None, "text/plain"))
    val frame = await(page.outgoingMessages.pull()).get
    "\"([^\"]+)\"".r.findFirstMatchIn(frame).get.group(1)
  }

  private def take(page: Frontend[Future], source: Stream[Future, Bytes]): Stream[Future, Bytes] =
    await(page.resolveFileDownload(offer(page, source))).get.stream

  "Frontend download ownership" should "detach serving and unused sources without joining a blocked finalizer" in {
    val page = browser()
    val release = Promise[Unit]()
    val serving = new Source(release = release.future)
    val unused = new Source
    try {
      val body = take(page, serving)
      offer(page, unused)
      await(page.close())
      await(page.close())
      val writer = body.cancel()
      writer.isCompleted shouldBe false
      release.success(())
      await(writer)
      serving.checkCanceled()
      unused.checkCanceled()
    } finally release.trySuccess(())
  }

  it should "publish the failed pull before joining a finalizer that waits for the writer to close" in {
    val page = browser()
    val entered, closed = Promise[Unit]()
    val error = new IllegalStateException("download failed")
    val source = new Source(Future.failed(error), release = {
      entered.success(())
      await(closed.future)
      Future.unit
    })
    try {
      val body = take(page, source)
      val pull = body.pull()
      await(entered.future)
      await(pull.failed) should be theSameInstanceAs error
      val first = body.cancel()
      val second = body.cancel()
      first.isCompleted shouldBe false
      second.isCompleted shouldBe false
      await(page.close())
      closed.success(())
      await(first)
      await(second)
      source.checkCanceled()
    } finally {
      closed.trySuccess(())
      await(page.close())
    }
  }

  it should "join a page stop through late acquisition and real cleanup" in {
    val page = browser()
    val opened = Promise[Stream[Future, Bytes]]()
    val started, releasing, complete = Promise[Unit]()
    val inner = new Source(release = { releasing.success(()); complete.future })
    val stream = Stream.onFirstPull[Future, Bytes] { started.success(()); opened.future }
    try {
      val body = take(page, stream)
      val read = body.pull()
      await(started.future)
      await(page.close())
      val writer = body.cancel()
      writer.isCompleted shouldBe false
      opened.success(inner)
      await(releasing.future)
      writer.isCompleted shouldBe false
      complete.success(())
      await(writer)
      await(read.failed) shouldBe a[CancellationException]
      inner.checkCanceled()
    } finally {
      opened.trySuccess(inner)
      complete.trySuccess(())
      await(page.close())
    }
  }

  it should "keep the pull failure primary and report separate page cleanup failure only once" in {
    val recorded = new TimerTestSupport.Reports
    val reported = Promise[Unit]()
    val broken = new Reporter {
      export recorded.{error as _, *}
      def error(message: String): Unit = recorded.error(message)
      def error(message: String, cause: Throwable): Unit = {
        recorded.error(message, cause)
        reported.trySuccess(())
        throw new IllegalStateException("broken reporter")
      }
    }
    val page = new Frontend[Future](Queue[Future, String]().stream, None)(
      using Effect.futureEffect, broken, summon[ExecutionContext]
    )
    val failed = new IllegalStateException("read")
    val cleanup = new IllegalStateException("cleanup")
    val source = new Source(Future.failed(failed), Future.failed(cleanup))
    try {
      val body = take(page, source)
      await(body.pull().failed) should be theSameInstanceAs failed
      await(body.cancel())
      await(body.cancel())
      await(reported.future)
      recorded.errors.map(_._2) shouldBe Vector(cleanup)
      source.checkCanceled()
    } finally await(page.close())
  }

  it should "join a writer-owned release while only the owner receives its failure" in {
    val page = browser()
    val cleanup = new IllegalStateException("cleanup")
    val releasing = Promise[Unit]()
    val source = new Source(release = releasing.future)
    try {
      val body = take(page, source)
      val owner = body.cancel()
      val joined = body.cancel()
      await(page.close())
      owner.isCompleted shouldBe false
      joined.isCompleted shouldBe false
      releasing.failure(cleanup)
      await(owner.failed) should be theSameInstanceAs cleanup
      await(joined)
      await(body.cancel())
      source.checkCanceled()
    } finally {
      releasing.trySuccess(())
      await(page.close())
    }
  }

  it should "leave an offer available when the request ended before the claim" in {
    val page = browser()
    val source = new Source
    try {
      val id = offer(page, source)
      val ended = new DownloadHandoff[Future]
      ended.finish(None) shouldBe None
      await(page.resolveFileDownload(id, Some(ended))) shouldBe None
      source.cancels.get() shouldBe 0
      val receiver = new DownloadHandoff[Future]
      val claimed = await(page.resolveFileDownload(id, Some(receiver))).get.stream
      receiver.finish(Some(claimed)) shouldBe None
      receiver.finish(None) shouldBe None
      await(claimed.pull()) shouldBe defined
      await(claimed.cancel())
      source.checkCanceled()
    } finally await(page.close())
  }

  it should "reject a new download after close before claiming the caller's stream" in {
    val page = browser()
    val source = new Source
    await(page.close())
    await(page.downloadFile("late", source, None, "text/plain").failed) shouldBe a[SessionAccessDenied]
    source.cancels.get() shouldBe 0
  }

  it should "release a registered source when its announcement is refused during reload" in {
    val page = browser()
    val source = new Source
    try {
      page.retireAfterStorageFailure(() => true) shouldBe true
      await(page.reloadAfterStorageFailure())
      await(page.downloadFile("late", source, None, "text/plain").failed) shouldBe a[SessionAccessDenied]
      source.checkCanceled()
      await(page.outgoingMessages.pull()) shouldBe Some("[1 ]")
    } finally await(page.close())
    source.checkCanceled()
  }

  it should "retire metadata on EOF and replay EOF without another pull or cancel" in {
    val page = browser()
    val source = new Source(Future.successful(None))
    val id = offer(page, source)
    await(page.describeFileDownload(id)) shouldBe defined
    val body = await(page.resolveFileDownload(id)).get.stream
    await(page.describeFileDownload(id)) shouldBe defined
    await(body.pull()) shouldBe None
    await(page.resolveFileDownload(id)) shouldBe None
    await(page.describeFileDownload(id)) shouldBe None
    await(page.close())
    await(body.pull()) shouldBe None
    source.pulls.get() shouldBe 1
    source.cancels.get() shouldBe 0
  }

  for (stopPage <- List(false, true); chunk <- List(false, true)) {
    it should s"abort a pending unsized response on cancellation (page=$stopPage, late data=$chunk)" in {
      val page = browser()
      val pending = Promise[Option[Bytes]]()
      val source = new Source(pending.future)
      try {
        val body = take(page, source)
        val reading = body.pull()
        await(if (stopPage) page.close() else body.cancel())
        pending.success(Option.when(chunk)(Bytes.empty))
        await(reading.failed) shouldBe a[CancellationException]
        await(body.pull().failed) shouldBe a[CancellationException]
        await(body.cancel())
        source.pulls.get() shouldBe 1
        source.checkCanceled()
      } finally await(page.close())
    }
  }

  it should "abort between chunks without a stack trace for an expected page close" in {
    val page = browser()
    val source = new Source
    val body = take(page, source)
    await(body.pull()) shouldBe defined
    await(page.close())
    val error = await(body.pull().failed)
    error shouldBe a[CancellationException]
    error.getClass.getSimpleName shouldBe "DownloadCanceled"
    error.getStackTrace shouldBe empty
    source.pulls.get() shouldBe 1
  }

  it should "refuse new work and late bytes after retirement while keeping output open" in {
    val page = browser()
    val serving, unused = new Source
    val late = Promise[Option[Bytes]]()
    val pending = new Source(late.future)
    try {
      val body = take(page, serving)
      val id = offer(page, unused)
      val reading = take(page, pending).pull()
      await(body.pull()) shouldBe defined
      page.retire()
      await(page.resolveFileDownload(id).failed) shouldBe a[SessionAccessDenied]
      await(page.describeFileDownload(id).failed) shouldBe a[SessionAccessDenied]
      await(body.pull().failed) shouldBe a[CancellationException]
      late.success(Some(Bytes.empty))
      await(reading.failed) shouldBe a[CancellationException]
      serving.pulls.get() shouldBe 1
      serving.checkCanceled()
      pending.checkCanceled()
      await(page.reload())
      await(page.outgoingMessages.pull()) shouldBe Some("[1 ]")
    } finally await(page.close())
    unused.checkCanceled()
  }

  for (head <- List(false, true)) {
    it should s"check page authority before selection and preserve unrelated errors (head=$head)" in {
      var allowed = true
      val error = new IllegalStateException("authority")
      val source = new Source
      val page = browser(if (allowed) Future.unit else Future.failed(error))
      val id = offer(page, source)
      allowed = false
      val result = if (head) page.describeFileDownload(id) else page.resolveFileDownload(id)
      await(result.failed) should be theSameInstanceAs error
      source.pulls.get() shouldBe 0
      source.checkCanceled()
    }
  }

  private enum Check { case Get, Head, Page, Chunk }

  for (check <- Check.values; same <- List(false, true)) {
    it should s"keep the refusal at $check primary when page cleanup fails (same error=$same)" in {
      val owner = new StateRepository.OwnerRefusals
      val refusal = owner.reject(StorageProtocol.Rejection.Lost)
      val cleanup = if (same) refusal else new IllegalStateException("closing the input")
      val reports = new TimerTestSupport.Reports
      reports.failing = true
      val closed = Promise[Unit]()
      val delayed = check == Check.Head || check == Check.Chunk
      val input = new Stream[Future, String] {
        def pull(): Future[Option[String]] = Future.never
        def cancel(): Future[Unit] = if (delayed) closed.future else throw cleanup
      }
      var live = true
      val admission = new OutputAdmission[Future] {
        override private[spoonbill] def lostOwner(error: Throwable): Boolean = owner.lost(error)
        def apply[A](value: A): Future[A] =
          if (value.isInstanceOf[Bytes]) Future.failed(refusal) else Future.successful(value)
      }
      val page = new Frontend[Future](input, None,
        beforeUserCallback = Some(() => if (live) Future.unit else Future.failed(refusal)),
        outputAdmission = Some(admission)
      )(using Effect.futureEffect, reports, summon[ExecutionContext])
      val source = new Source
      val id = offer(page, source)
      val result = check match {
        case Check.Get  => live = false; page.resolveFileDownload(id)
        case Check.Head => live = false; page.describeFileDownload(id)
        case _ =>
          val body = await(page.resolveFileDownload(id)).get.stream
          live = check == Check.Chunk
          body.pull()
      }
      if (delayed) {
        result.isCompleted shouldBe false
        closed.failure(cleanup)
      }
      val error = await(result.failed)
      check match {
        case Check.Get | Check.Head => error shouldBe a[SessionAccessDenied]
        case _ => error should be theSameInstanceAs refusal
      }
      await(page.close())
      source.checkCanceled()
      reports.errors.map(_._2) shouldBe (if (same) Vector.empty else Vector(cleanup))
    }
  }

  private enum DuringPageCheck { case WriterCancels, ViewRetires, StorageFails }

  for (event <- DuringPageCheck.values) {
    it should s"skip output admission after a late page approval ($event)" in {
      val permission, checking = Promise[Unit]()
      val checks = new AtomicInteger
      val source, unused = new Source
      def checkPage(): Future[Unit] =
        if (source.pulls.get() == 0) Future.unit
        else {
          checking.trySuccess(())
          permission.future
        }
      val page = browser(checkPage(), Some(new OutputAdmission[Future] {
        def apply[A](value: A): Future[A] = value match {
          case _: Bytes => checks.incrementAndGet(); Future.failed(new SessionAccessDenied)
          case _        => Future.successful(value)
        }
      }))
      try {
        val body = take(page, source)
        offer(page, unused)
        val reading = body.pull()
        await(checking.future)
        reading.isCompleted shouldBe false
        event match {
          case DuringPageCheck.WriterCancels => await(body.cancel())
          case DuringPageCheck.ViewRetires   => page.retire()
          case DuringPageCheck.StorageFails  =>
            page.retireAfterStorageFailure(() => true) shouldBe true
            await(page.reloadAfterStorageFailure())
        }
        permission.success(())
        await(reading.failed) shouldBe a[CancellationException]
        checks.get() shouldBe 0
        source.checkCanceled()
        unused.cancels.get() shouldBe 0
        if (event == DuringPageCheck.WriterCancels) page.interactionIsLive shouldBe true
        else {
          if (event == DuringPageCheck.ViewRetires) await(page.reload())
          await(page.outgoingMessages.pull()) shouldBe Some("[1 ]")
        }
      } finally await(page.close())
      source.checkCanceled()
      unused.checkCanceled()
    }
  }

  private def delayedCheck(checking: Promise[Unit], permission: Future[Unit]): Frontend[Future] =
    browser(admit = Some(new OutputAdmission[Future] {
      def apply[A](value: A): Future[A] = value match {
        case _: Bytes =>
          checking.success(())
          permission.map(_ => value)
        case _ => Future.successful(value)
      }
    }))

  it should "honor a real refusal from a chunk check started before the writer canceled" in {
    val permission = Promise[Unit]()
    val checking = Promise[Unit]()
    val denied = new SessionAccessDenied
    val page = delayedCheck(checking, permission.future)
    val source, sibling = new Source
    val body = take(page, source)
    offer(page, sibling)
    val reading = body.pull()
    await(checking.future)
    await(body.cancel())
    permission.failure(denied)
    await(reading.failed) should be theSameInstanceAs denied
    page.interactionIsLive shouldBe false
    source.checkCanceled()
    sibling.checkCanceled()
  }

  it should "check the page before admitting the bytes of a delayed read" in {
    val denied = new IllegalStateException("authority")
    val checks = new AtomicInteger
    val later = Promise[Option[Bytes]]()
    val source = new Source(later.future)
    var live = true
    val page = browser(if (live) Future.unit else Future.failed(denied), Some(new OutputAdmission[Future] {
      def apply[A](value: A): Future[A] = {
        if (value.isInstanceOf[Bytes]) checks.incrementAndGet()
        Future.successful(value)
      }
    }))
    val reading = take(page, source).pull()
    live = false
    later.success(Some(Bytes.empty))
    await(reading.failed) should be theSameInstanceAs denied
    checks.get() shouldBe 0
    source.checkCanceled()
  }

  it should "deliver the frozen bytes even if the producer reuses its array during admission" in {
    val buffer = Array[Byte](1, 2, 3)
    val page = browser(admit = Some(new OutputAdmission[Future] {
      def apply[A](value: A): Future[A] = {
        if (value.isInstanceOf[Bytes]) buffer(0) = 9
        Future.successful(value)
      }
    }))
    try {
      val body = take(page, new Source(Future.successful(Some(Bytes.wrap(buffer)))))
      await(body.pull()).get.asArray.toList shouldBe List[Byte](1, 2, 3)
      buffer(0) shouldBe 9
    } finally await(page.close())
  }

  it should "keep a claim exclusive and release it on close if the recipient abandons it" in {
    val failure = new IllegalStateException("recipient")
    var reject = false
    val checked = Effect.future(Effect.FutureInstrumentation(continuation = Some(() => if (reject) throw failure)))
    val page = new Frontend[Future](Queue[Future, String]().stream, None)(
      using checked, Reporter.PrintReporter, summon[ExecutionContext]
    )
    val source = new Source
    try {
      val id = offer(page, source)
      val selected = page.resolveFileDownload(id)
      // A caller can fail after selection without pulling or canceling.
      reject = true
      val abandoned = checked.map(selected)(_ => fail("recipient ran"))
      reject = false
      await(abandoned.failed) should be theSameInstanceAs failure
      await(page.resolveFileDownload(id)) shouldBe None
      source.pulls.get() shouldBe 0
    } finally {
      reject = false
      await(page.close())
    }
    source.checkCanceled()
  }

  it should "wait for a concurrent storage failure to select its reload before closing on a denial" in {
    val permission, checking = Promise[Unit]()
    val page = delayedCheck(checking, permission.future)
    val failure = new IllegalStateException("late denial")
    val denier = new Thread(() => { permission.failure(failure); () })
    try {
      val reading = take(page, new Source).pull()
      await(checking.future)
      page.retireAfterStorageFailure { () =>
        // The publication lock is held, but the reload has yet to be selected.
        // Parasitic callbacks run the denial on the thread answering the check.
        denier.start()
        val limit = System.nanoTime() + 3.seconds.toNanos
        while (denier.isAlive && denier.getState != Thread.State.BLOCKED && System.nanoTime() < limit) Thread.`yield`()
        denier.getState shouldBe Thread.State.BLOCKED
        true
      } shouldBe true
      await(reading.failed) should be theSameInstanceAs failure
      await(page.reloadAfterStorageFailure())
      await(page.outgoingMessages.pull()) shouldBe Some("[1 ]")
    } finally {
      denier.join(5000)
      await(page.close())
    }
    denier.isAlive shouldBe false
  }

  it should "preserve a queued reload on a late denial and leave cleanup to explicit close" in {
    val permission, checking = Promise[Unit]()
    val page = delayedCheck(checking, permission.future)
    val source, unused = new Source
    val failure = new IllegalStateException("late denial")
    try {
      offer(page, unused)
      val waiting = page.evalJs("1")
      await(page.outgoingMessages.pull()) shouldBe defined
      val reading = take(page, source).pull()
      await(checking.future)
      page.retireAfterStorageFailure(() => true) shouldBe true
      await(page.reloadAfterStorageFailure())
      permission.failure(failure)
      await(reading.failed) should be theSameInstanceAs failure
      source.checkCanceled()
      unused.cancels.get() shouldBe 0
      waiting.isCompleted shouldBe false
      await(page.outgoingMessages.pull()) shouldBe Some("[1 ]")
      await(page.close())
      unused.checkCanceled()
      waiting.isCompleted shouldBe true
      await(page.outgoingMessages.pull()) shouldBe None
    } finally await(page.close())
  }

  it should "withdraw an unused offer when explicitly closed with a reload still queued" in {
    val page = browser()
    val unused = new Source
    offer(page, unused)
    page.retireAfterStorageFailure(() => true) shouldBe true
    await(page.reloadAfterStorageFailure())
    await(page.close())
    unused.checkCanceled()
  }

  it should "cancel outside the registry lock and let the writer await its source" in {
    val page = browser()
    val gate = Promise[Unit]()
    val release = Promise[Unit]()
    val inspected = Promise[Boolean]()
    val other = offer(page, new Source(release = release.future))
    // The source waits for another thread to look in the same registry.
    val observer = new Thread(() => {
      await(gate.future)
      inspected.completeWith(page.describeFileDownload(other).map(_.isDefined))
      ()
    })
    val body = take(page, new Source(release = {
      gate.success(())
      await(inspected.future) shouldBe true
      release.future
    }))
    observer.start()
    try {
      val cancel = body.cancel()
      cancel.isCompleted shouldBe false
      await(page.close())
      release.success(())
      await(cancel)
    } finally {
      gate.trySuccess(())
      release.trySuccess(())
      observer.join(5000)
      await(page.close())
    }
    observer.isAlive shouldBe false
  }
}
