package spoonbill.state.testkit

import avocet.Id
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.Qsid
import spoonbill.core.security.ViewKey
import spoonbill.state.ownership.{GuardedRepository, LeaseRetirement, StorageProtocol}
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*
import StorageProtocol.Retention.*

object StorageConformance {
  type Repository = GuardedRepository

  /** Two independent clients of one namespace. Either client can commit,
    * cancel or replay a command admitted by the other.
    */
  trait Store {
    def first: Repository
    def second: Repository

    /** Set the shared store clock to this absolute millisecond value.
      * Start at zero and keep time fixed between calls.
      */
    def at(millis: Long): Unit
  }

  /** Optional fixture for checkLeaseRetirement. The synchronous control
    * client shares this store and clock and can be one of the two clients.
    */
  trait RetiringStore extends Store {
    def control: LeaseRetirement
  }
}

/** Extend this ScalaTest suite to check a page storage adapter. Use the
  * same admission, commit and read logic as in production. Separately test
  * concurrency, failures and cancellation at the real transaction boundary.
  */
trait StorageConformance extends AnyFlatSpec with Matchers {
  import StorageConformance.*

  /** Provision a fresh empty namespace with the supplied policy and quotas.
    * A test can open several stores. Give each a distinct store id and keep
    * all of them available until the test finishes. Use ScalaTest's
    * withFixture to release resources even when an assertion fails.
    */
  def open(limits: Limits): Store

  private val limits = Limits(
    leaseFor = Millis(10), renderFor = Millis(5), commitWithin = Millis(30), retryFor = Millis(60),
    instances = 4, unclaimed = 4, views = 4, operations = 64, nodesPerPage = 4, bytesPerPage = 64
  )
  private val pageKey = Qsid.of("device", "page").viewKey
  private val other   = Qsid.of("device", "other").viewKey
  private val service = InstanceId(new UUID(0, 1))
  private val initial = Vector[Byte](1, 2)
  private val edit    = Vector[Byte](3)
  private val keep    = KeepFor(Millis(4))
  private val guarded = limits.copy(namespace = Namespace.Guarded, renewals = 2, releases = 12)

  extension (repo: Repository) {
    private def queue(command: Command): OperationId =
      repo.admit(command).fold(reason => fail(s"Admission failed for $command: $reason"), identity)
    private def send(command: Command): Result = repo.commit(repo.queue(command))
    private def register(id: InstanceId = service): Lease = repo.send(Register(id)) match {
      case Registered(lease) => lease
      case result            => fail(s"Registration failed: $result")
    }
    private def reserve(lease: Lease, view: ViewKey = pageKey): RenderToken =
      reserved(repo.send(Reserve(lease, view)))
    private def publish(lease: Lease, view: ViewKey = pageKey): PageRef = {
      val token = repo.reserve(lease, view)
      repo.send(Publish(token, initial, Millis(4))) shouldBe Published(token.page)
      token.page
    }
  }

  private def reserved(result: Result): RenderToken = result match {
    case Reserved(token) => token
    case _               => fail(s"Reservation failed: $result")
  }

  private def claimed(result: Result): (Owner, Long) = result match {
    case Claimed(owner, revision) => owner -> revision
    case _                        => fail(s"Acquisition failed: $result")
  }

  /** If the control client supports graceful shutdown, return a RetiringStore
    * from open and call checkLeaseRetirement(open) in the suite body.
    */
  protected final def checkLeaseRetirement(fixture: Limits => RetiringStore): Unit = {
    "Lease retirement" should "match the exact store, instance and epoch" in {
      val db = fixture(limits)
      val beside = fixture(limits)
      val lease = db.first.register()
      val foreign = beside.first.register()
      // Another store can use the same instance and epoch numbers.
      val neighbours = for ((view, retention) <- List(pageKey -> Discard, other -> keep))
        yield claimed(beside.first.send(Claim(foreign, beside.first.publish(foreign, view), retention)))
      val peer = db.second.register(InstanceId(new UUID(0, 2)))
      val (owner, rev) = claimed(db.first.send(Claim(lease, db.first.publish(lease), Discard)))
      val pending = db.second.reserve(peer, other)

      // A client may reject a foreign store id locally or ignore the call.
      try db.control.retire(lease.copy(store = foreign.store))
      catch { case _: IllegalArgumentException => () }
      db.control.retire(lease.copy(instance = peer.instance))
      db.control.retire(lease.copy(epoch = peer.epoch))
      db.second.read(owner, None) shouldBe ReadResult.Snapshot(rev, Map(Id.TopLevel -> initial))
      db.control.retire(lease)
      db.second.read(owner, None) shouldBe ReadResult.Lost
      db.first.renderRejection(pending, published = false) shouldBe None
      beside.second.send(Renew(foreign)) shouldBe Renewed
      for ((page, revision) <- neighbours)
        beside.second.read(page, None) shouldBe ReadResult.Snapshot(revision, Map(Id.TopLevel -> initial))
    }

    it should "fence pending work, free unfinished renders and preserve fresh pages and successors" in {
      val db = fixture(limits.copy(instances = 1))
      val lease = db.first.register()
      val (owner, rev) = claimed(db.first.send(Claim(lease, db.first.publish(lease), Discard)))
      val fresh = db.first.publish(lease, other)
      val rendering = db.first.reserve(lease, Qsid.of("device", "pending").viewKey)
      val publish = db.first.queue(Publish(rendering, initial, Millis(4)))
      val write = db.first.queue(Write(owner, rev, Id.TopLevel, edit))
      val renewal = db.first.queue(Renew(lease))

      db.control.retire(lease)
      for (id <- List(publish, write, renewal)) db.second.commit(id) shouldBe Rejected(Rejection.Lost)
      db.second.commit(OperationId(lease.store, lease.epoch)) shouldBe Registered(lease)
      val next = db.second.register()
      val (successor, revision) = claimed(db.second.send(Claim(next, fresh, Discard)))
      db.second.reserve(next).page should not be owner.page
      val restarted = db.second.reserve(next, rendering.page.key)
      db.control.retire(lease)
      db.first.read(successor, None) shouldBe ReadResult.Snapshot(revision, Map(Id.TopLevel -> initial))
      db.first.renderRejection(restarted, published = false) shouldBe None
    }

    for (mode <- List(Namespace.Guarded, Namespace.Projected)) {
      it should s"keep confirmed $mode roots and discard provisional ones" in {
        val db = fixture(guarded.copy(namespace = mode))
        val lease = db.first.register()
        val root = if (mode == Namespace.Projected) Vector.empty[Byte] else initial
        def acquire(key: ViewKey): (Owner, Long) = {
          val token = db.first.reserve(lease, key)
          db.first.send(Publish(token, root, Millis(4))) shouldBe Published(token.page)
          claimed(db.first.send(AcquireGuarded(lease, token.page, GuardedSource.Initial, keep, provisional = true)))
        }
        val (confirmed, rev) = acquire(pageKey)
        val (provisional, _) = acquire(other)
        db.first.send(Confirm(confirmed)) shouldBe Confirmed
        val write = Option.when(mode == Namespace.Guarded)(db.first.queue(Write(confirmed, rev, Id.TopLevel, edit)))
        write.foreach(id => db.first.commit(id) shouldBe Changed(rev + 1))
        db.at(2)
        db.control.retire(lease)
        write.foreach(id => db.second.commit(id) shouldBe Changed(rev + 1))
        val next = db.second.register()
        db.second.reserve(next, other).page should not be provisional.page
        val (latest, expected) = if (write.isDefined) (rev + 1, edit) else (rev, root)
        val source = GuardedSource.Recovery(latest)
        db.second.observe(next, confirmed.page) shouldBe Some(source)
        val recover = AcquireGuarded(next, confirmed.page, source, keep, provisional = true)
        val (owner, revision) = claimed(db.second.send(recover))
        db.first.read(owner, None) shouldBe ReadResult.Snapshot(revision, Map(Id.TopLevel -> expected))
      }
    }

    for ((stop, deadline) <- List(2L -> 6L, 12L -> 14L)) {
      it should s"start retention at the earlier of stop ($stop) and lease expiry (10) even on replay" in {
        val db = fixture(limits)
        val lease = db.first.register()
        val page = db.first.publish(lease)
        val (_, rev) = claimed(db.first.send(Claim(lease, page, keep)))
        db.at(stop)
        db.control.retire(lease)
        db.at(deadline - 1)
        db.control.retire(lease)
        db.second.expiredCandidates(1) shouldBe empty
        db.at(deadline)
        db.second.expiredCandidates(1) shouldBe List(ExpiryCandidate.Retained(page, rev, deadline))
      }
    }
  }

  for (mode <- Namespace.values) {
    "Repository clients" should s"agree on $mode limits and store-issued identities" in {
      val policy = guarded.copy(namespace = mode)
      val db = open(policy)
      val cancelled = db.first.queue(Register(service))
      db.second.cancel(cancelled) shouldBe Rejected(Rejection.Cancelled)
      val registration = db.second.queue(Register(service))
      val store = registration.store
      for (client <- List(db.first, db.second)) {
        client.limits shouldBe policy
        if (mode != Namespace.Unguarded || client.storeId.isDefined) client.storeId shouldBe Some(store)
      }
      registration.value should be > cancelled.value
      val lease = Lease(store, service, registration.value)
      db.first.commit(registration) shouldBe Registered(lease)
      val reservation = db.first.queue(Reserve(lease, pageKey))
      reservation.value should be > lease.epoch
      val token = reserved(db.second.commit(reservation))
      token shouldBe RenderToken(PageRef(store, pageKey, token.page.generation), reservation, lease)
      val publication = db.second.queue(Publish(token, Vector.empty, Millis(4)))
      publication.store shouldBe store
      publication.value should be > reservation.value
      db.first.commit(publication) shouldBe Published(token.page)
      val acquire = if (mode == Namespace.Unguarded) Claim(lease, token.page, keep)
        else AcquireGuarded(lease, token.page, GuardedSource.Initial, keep, provisional = true)
      val claim = db.first.queue(acquire)
      claim.store shouldBe store
      claim.value should be > publication.value
      db.second.commit(claim) shouldBe Claimed(Owner(token.page, lease, claim.value), 1)
    }
  }

  "An empty replacement store" should "reject the old store's pages, receipts, leases and expiry hints" in {
    val old = open(limits)
    val db  = open(limits)
    val before = old.first.register()
    val after  = db.first.register()
    val past   = old.first.publish(before)
    val page   = db.first.publish(after)
    val previous = old.first.queue(Claim(before, past, Discard))
    val current  = db.first.queue(Claim(after, page, Discard))
    // Both stores followed the same sequence, including the same instance and page keys.
    db.second.resolve(previous) shouldBe Unknown
    db.second.commit(previous) shouldBe Unknown
    db.second.resolve(current) shouldBe Pending
    db.second.send(Renew(before)) shouldBe Rejected(Rejection.Lost)
    db.second.send(Reserve(before, other)) shouldBe Rejected(Rejection.Lost)
    db.second.send(Claim(after, past, Discard)) shouldBe Rejected(Rejection.Stale)
    db.at(4)
    db.second.send(Expire(ExpiryCandidate.Fresh(past, 4))) shouldBe Rejected(Rejection.Stale)
    db.second.expiredCandidates(1) shouldBe List(ExpiryCandidate.Fresh(page, 4))
  }

  "Operation receipts" should "preserve outcomes through the retry window without extending the commit deadline" in {
    val policy = limits.copy(commitWithin = Millis(3), retryFor = Millis(4), operations = 3)
    val db = open(policy)
    db.second.limits shouldBe policy
    val applied    = db.first.queue(Register(service))
    val registered = db.first.commit(applied)
    val lease      = registered.asInstanceOf[Registered].lease
    val cancelled  = db.first.queue(Reserve(lease, pageKey))
    val delayed    = db.first.queue(Reserve(lease, other))
    db.second.cancel(cancelled) shouldBe Rejected(Rejection.Cancelled)
    db.at(2)
    db.second.resolve(delayed) shouldBe Pending
    db.at(3)
    db.first.commit(delayed) shouldBe Rejected(Rejection.Expired)
    db.at(6)
    db.first.admit(Reserve(lease, other)) shouldBe Left(Rejection.Capacity)
    db.second.commit(applied) shouldBe registered
    db.second.commit(cancelled) shouldBe Rejected(Rejection.Cancelled)
    db.second.cancel(delayed) shouldBe Rejected(Rejection.Expired)
    db.at(7)
    db.first.reserve(lease, other)
    db.first.reserve(lease, pageKey)
    List(applied, cancelled, delayed).foreach { id =>
      db.second.resolve(id) shouldBe Unknown
      db.second.commit(id) shouldBe Unknown
    }
    db.first.send(Register(service)) shouldBe Rejected(Rejection.AlreadyActive)
  }

  it should "preserve a conflict after the conflicting page has disappeared" in {
    val db = open(limits)
    val lease = db.first.register()
    val token = db.first.reserve(lease)
    val conflict = db.second.queue(Reserve(lease, pageKey))
    db.second.commit(conflict) shouldBe Rejected(Rejection.Conflict)
    db.first.send(Abort(token)) shouldBe Released
    db.first.commit(conflict) shouldBe Rejected(Rejection.Conflict)
    db.second.reserve(lease).page should not be token.page
  }

  "Protected receipts" should "keep renewals and releases available when ordinary work fills the store" in {
    val policy = limits.copy(commitWithin = Millis(3), retryFor = Millis(4), operations = 10, renewals = 2, releases = 2)
    val db     = open(policy)
    db.second.limits shouldBe policy
    val lease = db.first.register()
    val token = db.first.reserve(lease)
    val publish = Publish(token, initial, Millis(4))
    db.first.send(publish) shouldBe Published(token.page)
    val (owner, rev) = claimed(db.first.send(Claim(lease, token.page, Discard)))
    val missing = Claim(lease, token.page.copy(key = other), Discard)
    // Both failed claims have receipts. No ordinary command may take a seventh.
    for (_ <- 1 to 2) db.second.send(missing) shouldBe Rejected(Rejection.Missing)
    val ordinary = List(Register(service), Reserve(lease, other), publish, Abort(token), missing,
      Recover(lease, token.page, keep), Write(owner, rev, Id.TopLevel, edit), Delete(owner, rev, Id.TopLevel),
      Expire(ExpiryCandidate.Owned(owner, rev, 10)))
    ordinary.foreach(command => db.first.admit(command) shouldBe Left(Rejection.Capacity))

    val renew = Renew(lease)
    val release = Release(owner, Discard)
    val cancelled = db.first.queue(renew)
    db.second.cancel(cancelled) shouldBe Rejected(Rejection.Cancelled)
    val delayed = db.first.queue(release)
    db.at(1)
    db.second.send(renew) shouldBe Renewed
    db.first.admit(renew) shouldBe Left(Rejection.Capacity)
    db.at(3)
    db.second.commit(delayed) shouldBe Rejected(Rejection.Expired)
    db.first.send(release) shouldBe Released
    db.at(6)
    List(missing, renew, release).foreach(command => db.second.admit(command) shouldBe Left(Rejection.Capacity))

    // At equality only the time-zero receipts leave. Replay did not move them.
    db.at(7)
    db.first.resolve(cancelled) shouldBe Unknown
    db.first.resolve(delayed) shouldBe Unknown
    db.second.send(renew) shouldBe Renewed
    db.second.send(release) shouldBe Rejected(Rejection.Lost)
    List(renew, release).foreach(command => db.first.admit(command) shouldBe Left(Rejection.Capacity))
    db.first.reserve(lease)
  }

  it should "still serve ordinary traffic after a full window of steady renewals" in {
    val db = open(limits.copy(commitWithin = Millis(2), retryFor = Millis(3), operations = 10, renewals = 5, releases = 2))
    val lease = db.first.register()
    for (tick <- 1L to 10L) {
      db.at(tick)
      db.first.send(Renew(lease)) shouldBe Renewed
    }
    // Five live renewal receipts exceed the entire three-slot ordinary budget.
    db.first.admit(Renew(lease)) shouldBe Left(Rejection.Capacity)
    val page = db.second.publish(lease)
    val (owner, _) = claimed(db.second.send(Claim(lease, page, Discard)))
    db.second.admit(Reserve(lease, other)) shouldBe Left(Rejection.Capacity)
    db.first.send(Release(owner, Discard)) shouldBe Released
  }

  for (recoverFirst <- List(false, true)) {
    it should s"reserve room for release at acquisition commit during turnover (recover first=$recoverFirst)" in {
      val db = open(limits.copy(commitWithin = Millis(1), retryFor = Millis(2), renewals = 1, releases = 3))
      val lease = db.first.register()
      val retained = db.first.publish(lease)
      val fresh = db.second.publish(lease, other)
      val (original, _) = claimed(db.first.send(Claim(lease, retained, keep)))
      db.first.send(Release(original, keep)) shouldBe Released

      // One release receipt and two free places. Both requests are eligible
      // when admitted, but only the first commit can take those two places.
      val claim = Claim(lease, fresh, Discard)
      val recover = Recover(lease, retained, Discard, RecoveryScope.RootOnly)
      val a = db.first.queue(claim)
      val b = db.second.queue(recover)
      val (win, lose, retry) = if (recoverFirst) (b, a, claim) else (a, b, recover)
      val (owner, _) = claimed(db.first.commit(win))
      db.second.commit(lose) shouldBe Rejected(Rejection.Capacity)
      db.at(1)
      db.first.send(Release(owner, Discard)) shouldBe Released
      // No owner remains, but only one release receipt would fit.
      db.at(2)
      db.first.send(retry) shouldBe Rejected(Rejection.Capacity)
      db.at(3)
      val (next, revision) = claimed(db.second.send(retry))
      db.first.read(next, None) shouldBe ReadResult.Snapshot(revision, Map(Id.TopLevel -> initial))
      db.second.send(Release(next, Discard)) shouldBe Released
    }
  }

  it should "count an expired owner until the sweep retires it" in {
    val db = open(limits.copy(renewals = 1, releases = 2))
    val old = db.first.register()
    val (owner, rev) = claimed(db.first.send(Claim(old, db.first.publish(old), Discard)))
    db.at(10)
    val next = db.second.register()
    val claim = Claim(next, db.second.publish(next, other), Discard)
    db.second.send(claim) shouldBe Rejected(Rejection.Capacity)
    db.first.send(Expire(ExpiryCandidate.Owned(owner, rev, 10))) shouldBe Released
    claimed(db.second.send(claim))._1.lease shouldBe next
  }

  "Guarded observation" should "check the exact lease and page without consuming the last ordinary receipt" in {
    val db = open(guarded.copy(operations = 7, renewals = 1, releases = 2))
    val lease = db.first.register()
    val token = db.first.reserve(lease)
    val page = token.page
    db.second.observe(lease, page) shouldBe None
    db.first.send(Publish(token, initial, Millis(4))) shouldBe Published(page)
    val foreign = StoreId(new UUID(7, 8))
    db.second.observe(lease.copy(store = foreign), page) shouldBe None
    db.second.observe(lease.copy(instance = InstanceId(new UUID(0, 2))), page) shouldBe None
    db.second.observe(lease, page.copy(store = foreign)) shouldBe None
    db.second.observe(lease, page.copy(generation = page.generation + 1)) shouldBe None
    db.second.observe(lease, page) shouldBe Some(GuardedSource.Initial)
    val claim = db.first.queue(AcquireGuarded(lease, page, GuardedSource.Initial, keep, provisional = true))
    db.second.observe(lease, page) shouldBe None
    val (owner, _) = claimed(db.second.commit(claim))
    owner.page shouldBe page
    // Confirmation needs an ordinary receipt. Discard must still be possible.
    db.first.admit(Confirm(owner)) shouldBe Left(Rejection.Capacity)
    db.first.send(Release(owner, keep)) shouldBe Released
  }

  it should "refuse a source that does not match the page phase even when the revision matches" in {
    val db = open(guarded)
    val lease = db.first.register()
    val peer = db.second.register(InstanceId(new UUID(0, 2)))
    val token = db.first.reserve(lease)
    val page = token.page
    def acquire(source: GuardedSource): Result =
      db.second.send(AcquireGuarded(peer, page, source, keep, false))

    acquire(GuardedSource.Initial) shouldBe Rejected(Rejection.Stale)
    db.first.send(Publish(token, initial, Millis(4))) shouldBe Published(page)
    acquire(GuardedSource.Recovery(1)) shouldBe Rejected(Rejection.Stale)
    db.second.observe(peer, page) shouldBe Some(GuardedSource.Initial)

    val (owner, rev) = claimed(db.first.send(AcquireGuarded(lease, page, GuardedSource.Initial, keep, false)))
    acquire(GuardedSource.Initial) shouldBe Rejected(Rejection.Stale)
    acquire(GuardedSource.Recovery(rev)) shouldBe Rejected(Rejection.Stale)
    db.first.read(owner, None) shouldBe ReadResult.Snapshot(rev, Map(Id.TopLevel -> initial))
  }

  it should "check deadlines again at acquisition even before a sweep" in {
    val db = open(guarded)
    val lease = db.first.register()
    val fresh = db.first.publish(lease)
    val retained = db.first.publish(lease, other)
    val (owner, rev) = claimed(db.first.send(AcquireGuarded(lease, retained, GuardedSource.Initial, keep, false)))
    db.first.send(Release(owner, keep)) shouldBe Released
    db.at(3)
    val pending = List(fresh -> GuardedSource.Initial, retained -> GuardedSource.Recovery(rev)).map { case (page, src) =>
      db.second.observe(lease, page) shouldBe Some(src)
      page -> db.second.queue(AcquireGuarded(lease, page, src, keep, false))
    }
    db.at(4)
    pending.foreach { case (page, id) =>
      db.first.observe(lease, page) shouldBe None
      db.first.commit(id) shouldBe Rejected(Rejection.Stale)
    }
    db.second.expiredCandidates(2).foreach(c => db.first.send(Expire(c)) shouldBe Released)
    db.at(9)
    val next = db.first.publish(lease)
    db.second.send(AcquireGuarded(lease, fresh, GuardedSource.Initial, keep, false)) shouldBe Rejected(Rejection.Stale)
    val delayed = db.first.queue(AcquireGuarded(lease, next, GuardedSource.Initial, keep, false))
    val mismatched = db.first.queue(AcquireGuarded(lease, next, GuardedSource.Recovery(1), keep, false))
    db.at(10)
    db.second.observe(lease, next) shouldBe None
    db.second.commit(delayed) shouldBe Rejected(Rejection.Lost)
    db.second.commit(mismatched) shouldBe Rejected(Rejection.Lost)
    db.first.observe(db.second.register(), next) shouldBe Some(GuardedSource.Initial)
  }

  it should "reject a mismatched source before checking release capacity at commit" in {
    val db = open(guarded.copy(releases = 2))
    val lease = db.first.register()
    val page = db.first.publish(lease)
    val next = db.first.publish(lease, other)
    val matching = db.second.queue(AcquireGuarded(lease, next, GuardedSource.Initial, keep, false))
    val mismatched = db.second.queue(AcquireGuarded(lease, next, GuardedSource.Recovery(1), keep, false))
    // The first owner needs both release places, but view slots remain free.
    claimed(db.first.send(AcquireGuarded(lease, page, GuardedSource.Initial, keep, false)))
    db.second.commit(matching) shouldBe Rejected(Rejection.Capacity)
    db.second.commit(mismatched) shouldBe Rejected(Rejection.Stale)
  }

  it should "respect view and release capacity while allowing recovery in an occupied view slot" in {
    val db = open(guarded.copy(views = 1, releases = 2, commitWithin = Millis(1), retryFor = Millis(2)))
    val lease = db.first.register()
    val page = db.first.publish(lease)
    val otherPage = db.first.publish(lease, other)
    val (owner, rev) = claimed(db.first.send(AcquireGuarded(lease, page, GuardedSource.Initial, keep, false)))
    db.first.send(Release(owner, keep)) shouldBe Released
    val recover = AcquireGuarded(lease, page, GuardedSource.Recovery(rev), keep, false)
    // The release receipt holds one of the two places required by a new owner.
    db.second.observe(lease, page) shouldBe None
    db.second.send(recover) shouldBe Rejected(Rejection.Capacity)
    db.at(3)
    db.second.observe(lease, otherPage) shouldBe None
    db.second.send(AcquireGuarded(lease, otherPage, GuardedSource.Initial, keep, false)) shouldBe Rejected(Rejection.Capacity)
    db.second.observe(lease, page) shouldBe Some(GuardedSource.Recovery(rev))
    claimed(db.second.send(recover))._2 shouldBe rev + 1
  }

  "Guarded recovery" should "reject the old observation before and after admission and reset only the old children" in {
    val db = open(guarded)
    val lease = db.first.register()
    val peer = db.second.register(InstanceId(new UUID(0, 2)))
    val page = db.first.publish(lease)
    val first = AcquireGuarded(lease, page, GuardedSource.Initial, keep, false)
    db.second.send(Claim(peer, page, Discard)) shouldBe Rejected(Rejection.Stale)
    val (owner, rev) = claimed(db.first.send(first))
    db.second.observe(peer, page) shouldBe None
    db.second.send(Confirm(owner)) shouldBe Rejected(Rejection.Stale)
    val child = Id("1_2")
    db.first.send(Write(owner, rev, child, edit)) shouldBe Changed(rev + 1)
    db.first.send(Release(owner, keep)) shouldBe Released
    db.first.send(first) shouldBe Rejected(Rejection.Stale)
    db.first.send(Recover(lease, page, keep)) shouldBe Rejected(Rejection.Stale)
    db.first.send(Recover(lease, page, keep, RecoveryScope.RootOnly)) shouldBe Rejected(Rejection.Stale)

    val source = GuardedSource.Recovery(rev + 1)
    db.first.observe(lease, page) shouldBe Some(source)
    val old = AcquireGuarded(lease, page, source, keep, false)
    val delayed = db.first.queue(old)
    val (next, current) = claimed(db.second.send(AcquireGuarded(peer, page, source, keep, false)))
    current shouldBe rev + 2
    db.first.read(next, None) shouldBe ReadResult.Snapshot(current, Map(Id.TopLevel -> initial))
    db.second.send(Release(next, keep)) shouldBe Released

    // Same generation and deadline, no edits. A guard may still be opening
    // against the old revision, or its acquisition may already be queued.
    db.first.commit(delayed) shouldBe Rejected(Rejection.Stale)
    db.first.send(old) shouldBe Rejected(Rejection.Stale)
    val latest = GuardedSource.Recovery(current)
    db.second.observe(lease, page) shouldBe Some(latest)
    val id = db.first.queue(AcquireGuarded(lease, page, latest, keep, false))
    val (active, revision) = claimed(db.first.commit(id))
    db.first.send(Write(active, revision, child, edit)) shouldBe Changed(revision + 1)
    db.second.commit(id) shouldBe Claimed(active, revision)
    db.first.read(active, None) shouldBe ReadResult.Snapshot(revision + 1, Map(Id.TopLevel -> initial, child -> edit))
  }

  "A provisional claim" should "discard the first root when cancellation wins against confirmation" in {
    val db = open(guarded)
    val lease = db.first.register()
    val page = db.first.publish(lease)
    val (owner, rev) = claimed(db.first.send(AcquireGuarded(lease, page, GuardedSource.Initial, keep, true)))
    val id = db.first.queue(Confirm(owner))
    db.second.cancel(id) shouldBe Rejected(Rejection.Cancelled)
    db.first.commit(id) shouldBe Rejected(Rejection.Cancelled)
    db.first.read(owner, None) shouldBe ReadResult.Snapshot(rev, Map(Id.TopLevel -> initial))
    db.second.send(Release(owner, keep)) shouldBe Released
    db.first.reserve(lease).page should not be page
  }

  for (crash <- List(false, true); confirmed <- List(false, true)) {
    "A provisional recovery" should s"keep its root only on committed confirmation (crash=$crash, confirmed=$confirmed)" in {
      val db = open(guarded)
      val lease = db.first.register()
      val page = db.first.publish(lease)
      val (prior, rev) = claimed(db.first.send(AcquireGuarded(lease, page, GuardedSource.Initial, keep, false)))
      db.first.send(Release(prior, keep)) shouldBe Released
      val (owner, current) =
        claimed(db.second.send(AcquireGuarded(lease, page, GuardedSource.Recovery(rev), keep, true)))
      db.first.send(Write(owner, current, Id.TopLevel, edit)) shouldBe Changed(current + 1)
      db.first.send(Confirm(prior)) shouldBe Rejected(Rejection.Lost)
      val confirm = db.first.queue(Confirm(owner))
      val release = db.second.queue(Release(owner, keep))
      if (confirmed) {
        db.second.commit(confirm) shouldBe Confirmed
        db.first.send(Confirm(owner)) shouldBe Rejected(Rejection.Stale)
        db.first.read(owner, Some(current + 1)) shouldBe ReadResult.Unchanged(current + 1)
      }
      val next = if (crash) {
        db.at(10)
        if (!confirmed) db.first.commit(confirm) shouldBe Rejected(Rejection.Lost)
        db.first.commit(release) shouldBe Rejected(Rejection.Lost)
        db.first.send(Expire(ExpiryCandidate.Owned(owner, current + 1, 10))) shouldBe Released
        db.second.register()
      } else {
        db.first.commit(release) shouldBe Released
        lease
      }
      db.first.read(owner, None) shouldBe ReadResult.Lost
      if (confirmed) {
        db.first.cancel(confirm) shouldBe Confirmed
        val source = GuardedSource.Recovery(current + 1)
        db.second.observe(next, page) shouldBe Some(source)
        val (active, revision) = claimed(db.second.send(AcquireGuarded(next, page, source, keep, true)))
        db.first.commit(confirm) shouldBe Confirmed
        db.first.read(active, None) shouldBe ReadResult.Snapshot(revision, Map(Id.TopLevel -> edit))
        // Replaying the previous owner's confirmation must not confirm this one.
        db.first.send(Release(active, keep)) shouldBe Released
      } else db.first.commit(confirm) shouldBe Rejected(Rejection.Lost)
      db.second.observe(next, page) shouldBe None
      db.second.reserve(next).page should not be page
    }
  }

  "Namespace policy" should "refuse guarded operations on unguarded pages" in {
    val db = open(limits)
    val lease = db.first.register()
    val page = db.first.publish(lease)
    db.second.observe(lease, page) shouldBe None
    db.second.send(AcquireGuarded(lease, page, GuardedSource.Initial, keep, true)) shouldBe Rejected(Rejection.Stale)
    val (owner, _) = claimed(db.first.send(Claim(lease, page, keep)))
    db.first.send(Confirm(owner)) shouldBe Rejected(Rejection.Stale)
    db.first.send(Release(owner, Discard)) shouldBe Released
    db.second.send(Confirm(owner)) shouldBe Rejected(Rejection.Stale)
  }

  for (mode <- List(Namespace.Unguarded, Namespace.Projected)) {
    it should s"check the $mode policy before lease expiry at guarded acquisition" in {
      val db = open(guarded.copy(namespace = mode))
      val lease = db.first.register()
      val token = db.first.reserve(lease)
      db.first.send(Publish(token, Vector.empty, Millis(11))) shouldBe Published(token.page)
      val delayed = db.first.queue(AcquireGuarded(lease, token.page, GuardedSource.Initial, keep, false))
      db.at(10) // The lease has expired, but the page is still fresh.
      db.second.commit(delayed) shouldBe Rejected(Rejection.Stale)
    }
  }

  it should "admit only empty markers and provisional acquisitions for projected pages" in {
    val policy = guarded.copy(namespace = Namespace.Projected)
    val db = open(policy)
    db.second.limits shouldBe policy
    val lease = db.first.register()
    val token = db.first.reserve(lease)
    db.first.admit(Publish(token, initial, Millis(4))) shouldBe Left(Rejection.Stale)
    db.second.send(Publish(token, Vector.empty, Millis(4))) shouldBe Published(token.page)
    val page = token.page
    db.first.observe(lease, page) shouldBe Some(GuardedSource.Initial)
    db.first.send(Claim(lease, page, keep)) shouldBe Rejected(Rejection.Stale)
    db.first.send(AcquireGuarded(lease, page, GuardedSource.Initial, keep, false)) shouldBe Rejected(Rejection.Stale)
    val (owner, rev) = claimed(db.first.send(AcquireGuarded(lease, page, GuardedSource.Initial, keep, true)))
    db.first.admit(Write(owner, rev, Id.TopLevel, edit)) shouldBe Left(Rejection.Stale)
    db.first.admit(Write(owner, rev, Id.TopLevel, Vector.empty)) shouldBe Left(Rejection.Stale)
    db.first.admit(Delete(owner, rev, Id.TopLevel)) shouldBe Left(Rejection.Stale)
    db.second.send(Confirm(owner)) shouldBe Confirmed
    db.second.send(Release(owner, keep)) shouldBe Released
    val source = GuardedSource.Recovery(rev)
    db.first.observe(lease, page) shouldBe Some(source)
    db.first.send(AcquireGuarded(lease, page, source, keep, false)) shouldBe Rejected(Rejection.Stale)
    val (next, current) = claimed(db.first.send(AcquireGuarded(lease, page, source, keep, true)))
    db.second.read(next, None) shouldBe ReadResult.Snapshot(current, Map(Id.TopLevel -> Vector.empty[Byte]))
    db.first.send(Release(next, keep)) shouldBe Released
    db.second.reserve(lease).page should not be page
  }

  "A render check" should "require the exact reservation before publication and a fresh generation afterwards" in {
    val db     = open(limits)
    val repo   = db.first
    val peer   = db.second
    val lease  = repo.register()
    val token  = repo.reserve(lease)
    val next   = peer.register(InstanceId(new UUID(0, 2)))
    val second = peer.reserve(next, other)
    // Same instance, epoch, key, generation and reservation id in a different store.
    val beside  = open(limits).first
    val foreign = beside.reserve(beside.register())

    peer.renderRejection(token, published = false) shouldBe None
    peer.renderRejection(token, published = true) shouldBe Some(Rejection.Stale)
    peer.renderRejection(foreign, published = false) shouldBe Some(Rejection.Lost)
    val wrongInstance = token.copy(lease = lease.copy(instance = next.instance))
    peer.renderRejection(wrongInstance, published = false) shouldBe Some(Rejection.Lost)
    peer.renderRejection(token.copy(lease = next), published = false) shouldBe Some(Rejection.Stale)
    peer.renderRejection(token.copy(reservation = second.reservation), published = false) shouldBe Some(Rejection.Stale)

    repo.send(Publish(token, initial, Millis(5))) shouldBe Published(token.page)
    peer.renderRejection(token, published = false) shouldBe Some(Rejection.Stale)
    peer.renderRejection(token, published = true) shouldBe None
    peer.renderRejection(foreign, published = true) shouldBe Some(Rejection.Lost)
    val (owner, _) = claimed(peer.send(Claim(next, token.page, Discard)))
    repo.renderRejection(token, published = true) shouldBe Some(Rejection.Stale)
    peer.send(Release(owner, Discard)) shouldBe Released
    val replacement = peer.reserve(next)
    peer.send(Publish(replacement, initial, Millis(5))) shouldBe Published(replacement.page)
    repo.renderRejection(token, published = true) shouldBe Some(Rejection.Stale)
    repo.renderRejection(replacement, published = true) shouldBe None
  }

  it should "expire at the setup, freshness and renderer lease deadlines" in {
    val db      = open(limits)
    val lease   = db.first.register()
    val pending = db.first.reserve(lease)
    val fresh   = db.first.reserve(lease, other)
    db.first.send(Publish(fresh, initial, Millis(5))) shouldBe Published(fresh.page)
    db.at(4)
    db.second.renderRejection(pending, published = false) shouldBe None
    db.second.renderRejection(fresh, published = true) shouldBe None
    db.at(5)
    db.second.renderRejection(pending, published = false) shouldBe Some(Rejection.Expired)
    db.second.renderRejection(fresh, published = true) shouldBe Some(Rejection.Expired)
    db.second.send(Abort(pending)) shouldBe Released

    db.at(8)
    val later = db.first.reserve(lease)
    db.first.send(Publish(later, initial, Millis(5))) shouldBe Published(later.page)
    db.at(10) // The page remains fresh until 13, but the renderer's lease ends at 10.
    db.second.renderRejection(later, published = true) shouldBe Some(Rejection.Lost)
  }

  "A render reservation" should "survive contention, late abort and stale expiry after another service claims it" in {
    val db     = open(limits)
    val lease  = db.second.register()
    val render = db.first.reserve(db.first.register(InstanceId(new UUID(0, 2))))
    db.second.send(Reserve(lease, pageKey)) shouldBe Rejected(Rejection.Conflict)
    val abort = db.first.queue(Abort(render))
    db.at(3)
    db.first.send(Publish(render, initial, Millis(4))) shouldBe Published(render.page)
    db.at(6) // Past the setup deadline. Freshness began at publication.
    val (owner, revision) = claimed(db.second.send(Claim(lease, render.page, Discard)))
    db.first.commit(abort) shouldBe Rejected(Rejection.Stale)
    db.at(7)
    db.first.send(Expire(ExpiryCandidate.Fresh(render.page, 7))) shouldBe Rejected(Rejection.Stale)
    db.first.read(owner, None) shouldBe ReadResult.Snapshot(revision, Map(Id.TopLevel -> initial))
  }

  it should "fence both commits at lease expiry and allow exact cleanup after a stable restart" in {
    val db    = open(limits)
    val old   = db.first.register()
    db.at(8)
    val token   = db.first.reserve(old)
    val reserve = db.first.queue(Reserve(old, other))
    val publish = db.first.queue(Publish(token, edit, Millis(4)))
    db.at(10) // The reservation itself lasts until 13.
    db.second.commit(reserve) shouldBe Rejected(Rejection.Lost)
    db.second.commit(publish) shouldBe Rejected(Rejection.Lost)
    val next = db.second.register()
    db.second.reserve(next, other)
    db.second.resolve(token.reservation) shouldBe Reserved(token)
    db.first.commit(publish) shouldBe Rejected(Rejection.Lost)
    db.first.send(Publish(token, edit, Millis(4))) shouldBe Rejected(Rejection.Lost)
    db.second.send(Publish(token.copy(lease = next), edit, Millis(4))) shouldBe Rejected(Rejection.Stale)
    db.second.send(Abort(token.copy(lease = next))) shouldBe Rejected(Rejection.Stale)
    db.first.send(Abort(token)) shouldBe Released
    val page = db.second.publish(next)
    db.first.send(Abort(token)) shouldBe Rejected(Rejection.Stale)
    val (owner, revision) = claimed(db.second.send(Claim(next, page, Discard)))
    db.first.read(owner, None) shouldBe ReadResult.Snapshot(revision, Map(Id.TopLevel -> initial))
  }

  it should "reject a substituted live lease, instance or reservation without consuming the render" in {
    val db    = open(limits)
    val lease = db.first.register()
    val peer  = db.second.register(InstanceId(new UUID(0, 2)))
    val token = db.first.reserve(lease)
    val wrong = lease.copy(instance = peer.instance)
    db.second.send(Reserve(wrong, other)) shouldBe Rejected(Rejection.Lost)
    db.second.send(Publish(token.copy(lease = wrong), edit, Millis(4))) shouldBe Rejected(Rejection.Lost)
    val another = db.second.reserve(peer, other)
    for (bad <- List(token.copy(lease = peer), token.copy(reservation = another.reservation))) {
      db.second.send(Publish(bad, edit, Millis(4))) shouldBe Rejected(Rejection.Stale)
      db.second.send(Abort(bad)) shouldBe Rejected(Rejection.Stale)
    }
    db.second.send(Abort(token.copy(lease = wrong))) shouldBe Rejected(Rejection.Stale)
    db.first.send(Publish(token, initial, Millis(4))) shouldBe Published(token.page)
  }

  it should "publish under a renewed epoch after the reservation receipt expires and detach the fresh page" in {
    val db = open(limits.copy(commitWithin = Millis(1), retryFor = Millis(1), renderFor = Millis(15)))
    val lease = db.first.register()
    val token = db.first.reserve(lease)
    db.at(3)
    db.second.resolve(token.reservation) shouldBe Unknown
    db.first.send(Renew(lease)) shouldBe Renewed
    db.at(12)
    val publish = db.first.queue(Publish(token, initial, Millis(4)))
    db.first.commit(publish) shouldBe Published(token.page)
    db.at(13)
    val next = db.second.register()
    db.second.cancel(publish) shouldBe Published(token.page)
    db.second.expiredCandidates(1) shouldBe empty
    val (owner, revision) = claimed(db.second.send(Claim(next, token.page, Discard)))
    db.first.read(owner, None) shouldBe ReadResult.Snapshot(revision, Map(Id.TopLevel -> initial))
  }

  it should "sweep an abandoned render only at its setup deadline and with the original epoch" in {
    val db = open(limits)
    val lease = db.first.register()
    db.at(8)
    val token = db.first.reserve(lease)
    db.at(10)
    val next = db.second.register()
    db.second.expiredCandidates(1) shouldBe empty
    db.at(13)
    val due = ExpiryCandidate.Rendering(token, 13)
    db.second.expiredCandidates(1) shouldBe List(due)
    db.second.send(Expire(ExpiryCandidate.Rendering(token.copy(lease = next), 13))) shouldBe Rejected(Rejection.Stale)
    db.second.send(Expire(due)) shouldBe Released
    db.second.reserve(next).page should not be token.page
  }

  it should "reject a delayed publish if abort won and the same key was rendered again" in {
    val db      = open(limits)
    val lease   = db.first.register()
    val render  = db.first.reserve(lease)
    val publish = db.first.queue(Publish(render, edit, Millis(4)))
    db.second.send(Abort(render)) shouldBe Released
    val page = db.second.publish(lease)
    page.generation should not be render.page.generation
    db.first.commit(publish) shouldBe Rejected(Rejection.Stale)
    val (owner, revision) = claimed(db.second.send(Claim(lease, page, Discard)))
    db.second.read(owner, None) shouldBe ReadResult.Snapshot(revision, Map(Id.TopLevel -> initial))
  }

  it should "let the next render publish despite a delayed abort for the same key" in {
    val db    = open(limits)
    val lease = db.first.register()
    val old   = db.first.reserve(lease)
    val abort = db.first.queue(Abort(old))
    db.second.send(Abort(old)) shouldBe Released
    val next = db.second.reserve(lease)
    db.first.commit(abort) shouldBe Rejected(Rejection.Stale)
    db.second.send(Publish(next, initial, Millis(4))) shouldBe Published(next.page)
  }

  it should "reject a claim before publication and a recovery while the page is fresh" in {
    val db     = open(limits)
    val lease  = db.second.register()
    val render = db.first.reserve(lease)
    db.second.send(Claim(lease, render.page, Discard)) shouldBe Rejected(Rejection.NotFresh)
    db.first.send(Publish(render, initial, Millis(4))) shouldBe Published(render.page)
    db.second.send(Recover(lease, render.page, Discard)) shouldBe Rejected(Rejection.NotRetained)
    claimed(db.second.send(Claim(lease, render.page, Discard)))._1.page shouldBe render.page
  }

  it should "reject expiry for a replaced reservation even when both deadlines match" in {
    val db  = open(limits)
    val lease = db.first.register()
    val old = db.first.reserve(lease)
    db.first.send(Abort(old)) shouldBe Released
    val next = db.second.reserve(lease)
    db.at(5)
    db.first.send(Expire(ExpiryCandidate.Rendering(old, 5))) shouldBe Rejected(Rejection.Stale)
    db.second.send(Expire(ExpiryCandidate.Rendering(next, 5))) shouldBe Released
  }

  "Fresh expiry" should "win at equality and reject old tabs and duplicate sweeps after key reuse" in {
    val db    = open(limits)
    val lease = db.second.register()
    val page  = db.first.publish(lease)
    val claim = db.second.queue(Claim(lease, page, Discard))
    db.at(4)
    db.second.commit(claim) shouldBe Rejected(Rejection.Expired)
    val expiry = Expire(db.first.expiredCandidates(1).head)
    val late   = db.first.queue(expiry)
    db.second.send(expiry) shouldBe Released
    val next = db.second.publish(lease)
    next.generation should not be page.generation
    db.first.commit(late) shouldBe Rejected(Rejection.Stale)
    db.first.send(Claim(lease, page, Discard)) shouldBe Rejected(Rejection.Stale)
    claimed(db.second.send(Claim(lease, next, Discard)))._1.page shouldBe next
  }

  it should "recheck the generation and deadline of a fresh candidate even when its key is due" in {
    val db = open(limits)
    val lease = db.first.register()
    val old = db.first.reserve(lease)
    db.first.send(Abort(old)) shouldBe Released
    val page = db.second.publish(lease)
    db.first.send(Expire(ExpiryCandidate.Fresh(page, 4))) shouldBe Rejected(Rejection.Stale)
    db.at(4)
    db.first.send(Expire(ExpiryCandidate.Fresh(old.page, 4))) shouldBe Rejected(Rejection.Stale)
    db.first.send(Expire(ExpiryCandidate.Fresh(page, 3))) shouldBe Rejected(Rejection.Stale)
    db.first.send(Expire(ExpiryCandidate.Fresh(page, 4))) shouldBe Released
  }

  it should "expire a stalled reservation at the setup deadline and bound each batch" in {
    val db = open(limits)
    val lease = db.first.register()
    val render = db.first.reserve(lease)
    db.second.reserve(lease, other)
    db.at(5)
    db.first.send(Publish(render, initial, Millis(1))) shouldBe Rejected(Rejection.Expired)
    db.first.expiredCandidates(1).size shouldBe 1
    db.first.expiredCandidates(2).foreach(c => db.second.send(Expire(c)) shouldBe Released)
    db.first.expiredCandidates(2) shouldBe empty
    db.first.reserve(lease).page should not be render.page
  }

  it should "return the earliest deadline first when a sweep has room for only one page" in {
    val db = open(limits)
    val lease = db.first.register()
    val later = db.first.reserve(lease, other)
    val earlier = db.second.publish(lease)
    db.at(5)
    db.first.expiredCandidates(1) shouldBe List(ExpiryCandidate.Fresh(earlier, 4))
    db.first.send(Expire(ExpiryCandidate.Fresh(earlier, 4))) shouldBe Released
    db.second.expiredCandidates(1) shouldBe List(ExpiryCandidate.Rendering(later, 5))
  }

  it should "order unclaimed pages by generation at equal deadlines even when a render has an epoch" in {
    val db     = open(limits.copy(renderFor = Millis(4)))
    val lease  = db.first.register()
    val fresh  = db.first.publish(lease)
    val render = db.first.reserve(lease, other)
    db.at(4)
    db.second.expiredCandidates(1) shouldBe List(ExpiryCandidate.Fresh(fresh, 4))
    db.second.expiredCandidates(2) shouldBe List(ExpiryCandidate.Fresh(fresh, 4), ExpiryCandidate.Rendering(render, 4))
  }

  "An instance lease" should "reject claims and recoveries that commit at lease expiry before any sweep" in {
    val db    = open(limits)
    val lease = db.first.register()
    val (owner, _) = claimed(db.first.send(Claim(lease, db.first.publish(lease), Discard)))
    db.at(9)
    db.first.send(Release(owner, keep)) shouldBe Released
    val fresh   = db.first.publish(lease, other)
    val claim   = db.first.queue(Claim(lease, fresh, Discard))
    val recover = db.first.queue(Recover(lease, owner.page, Discard))
    db.at(10) // Both pages remain available until 13.
    db.first.commit(claim) shouldBe Rejected(Rejection.Lost)
    db.first.commit(recover) shouldBe Rejected(Rejection.Lost)
    val next = db.second.register()
    claimed(db.second.send(Claim(next, fresh, Discard)))._1.lease shouldBe next
    claimed(db.second.send(Recover(next, owner.page, Discard)))._1.lease shouldBe next
  }

  it should "reject a delayed discard at lease expiry and apply the crash policy" in {
    val db    = open(limits)
    val lease = db.first.register()
    val page  = db.first.publish(lease)
    val (owner, _) = claimed(db.first.send(Claim(lease, page, keep)))
    val discard = db.first.queue(Release(owner, Discard))
    db.at(10)
    db.first.commit(discard) shouldBe Rejected(Rejection.Lost)
    db.second.send(Expire(db.second.expiredCandidates(1).head)) shouldBe Released
    val (recovered, revision) = claimed(db.second.send(Recover(db.second.register(), page, Discard)))
    db.second.read(recovered, None) shouldBe ReadResult.Snapshot(revision, Map(Id.TopLevel -> initial))
  }

  it should "reject an exact owner expiry hint until the lease deadline" in {
    val db = open(limits)
    val lease = db.first.register()
    val (owner, revision) = claimed(db.first.send(Claim(lease, db.first.publish(lease), Discard)))
    val hint = Expire(ExpiryCandidate.Owned(owner, revision, 10))
    db.at(9)
    db.second.send(hint) shouldBe Rejected(Rejection.Stale)
    db.first.read(owner, Some(revision)) shouldBe ReadResult.Unchanged(revision)
    db.at(10)
    db.second.send(hint) shouldBe Released
  }

  it should "exclude a stable restart until expiry and a different instance from the live view" in {
    val db    = open(limits)
    val lease = db.first.register()
    val page  = db.first.publish(lease)
    val (owner, revision) = claimed(db.first.send(Claim(lease, page, keep)))
    val (discarded, _)    = claimed(db.first.send(Claim(lease, db.first.publish(lease, other), Discard)))
    db.at(9)
    db.second.send(Register(service)) shouldBe Rejected(Rejection.AlreadyActive)
    val replacement = db.second.register(InstanceId(new UUID(0, 2)))
    db.second.send(Claim(replacement, page, Discard)) shouldBe Rejected(Rejection.AlreadyOwned)
    val independent = db.second.publish(replacement, Qsid.of("device", "new").viewKey)
    claimed(db.second.send(Claim(replacement, independent, Discard)))._1.lease shouldBe replacement
    val renewal = db.first.queue(Renew(lease))
    val write   = db.first.queue(Write(owner, revision, Id.TopLevel, edit))
    db.at(10)
    val next = db.second.register()
    next.epoch should not be lease.epoch
    db.first.commit(renewal) shouldBe Rejected(Rejection.Lost)
    db.first.commit(write) shouldBe Rejected(Rejection.Lost)
    db.first.read(owner, Some(revision)) shouldBe ReadResult.Lost
    val candidates = db.first.expiredCandidates(4)
    candidates.size shouldBe 2
    candidates.foreach(c => db.second.send(Expire(c)) shouldBe Released)
    db.second.send(Recover(next, discarded.page, Discard)) shouldBe Rejected(Rejection.Missing)
    val (recovered, current) = claimed(db.second.send(Recover(next, page, Discard)))
    db.first.send(Release(owner, Discard)) shouldBe Rejected(Rejection.Lost)
    db.first.send(Expire(ExpiryCandidate.Owned(owner, revision, 10))) shouldBe Rejected(Rejection.Stale)
    db.second.read(recovered, None) shouldBe ReadResult.Snapshot(current, Map(Id.TopLevel -> initial))
  }

  it should "count crash retention from lease expiry even when a sweep is late" in {
    val db    = open(limits)
    val lease = db.first.register()
    val page  = db.first.publish(lease)
    claimed(db.first.send(Claim(lease, page, keep)))
    db.at(13)
    val next = db.second.register()
    db.second.send(Expire(db.second.expiredCandidates(1).head)) shouldBe Released
    db.at(14)
    db.second.send(Recover(next, page, Discard)) shouldBe Rejected(Rejection.Expired)
  }

  it should "free the key in one sweep when crash retention has already elapsed" in {
    val db = open(limits)
    val lease = db.first.register()
    val page = db.first.publish(lease)
    claimed(db.first.send(Claim(lease, page, keep)))
    db.at(14) // Lease expiry at 10 plus four milliseconds of retention.
    db.second.send(Expire(db.second.expiredCandidates(1).head)) shouldBe Released
    db.first.expiredCandidates(1) shouldBe empty
    db.first.reserve(db.first.register()).page should not be page
  }

  it should "reject a sweep for the previous owner even when the new lease has expired" in {
    val db    = open(limits)
    val lease = db.first.register()
    val page  = db.first.publish(lease)
    claimed(db.first.send(Claim(lease, page, keep)))
    db.at(10)
    val expiry = Expire(db.first.expiredCandidates(1).head)
    val late   = db.first.queue(expiry)
    db.second.send(expiry) shouldBe Released
    claimed(db.second.send(Recover(db.second.register(), page, keep)))
    db.at(20)
    db.first.commit(late) shouldBe Rejected(Rejection.Stale)
    db.second.send(Expire(db.second.expiredCandidates(1).head)) shouldBe Released
    db.at(23) // The second owner's snapshot survives until 24.
    claimed(db.second.send(Recover(db.second.register(), page, Discard)))._1.page shouldBe page
  }

  it should "renew other views without changing their revisions or renewing again on a lost reply" in {
    val db    = open(limits)
    val lease = db.first.register()
    val claim = db.first.queue(Claim(lease, db.first.publish(lease), Discard))
    val (live, revision) = claimed(db.first.send(Claim(lease, db.first.publish(lease, other), Discard)))
    db.first.commit(claim) // Caller cancels before it receives the committed acquisition.
    val resolved = db.second.resolve(claim)
    db.second.cancel(claim) shouldBe resolved
    val (retired, _) = claimed(resolved)
    db.second.send(Release(retired, Discard)) shouldBe Released
    db.at(9)
    val expiry  = db.second.queue(Expire(ExpiryCandidate.Owned(live, revision, 10)))
    val renewal = db.first.queue(Renew(lease))
    db.first.commit(renewal)
    db.at(10)
    db.second.commit(renewal) shouldBe Renewed
    db.second.commit(expiry) shouldBe Rejected(Rejection.Stale)
    db.first.read(retired, None) shouldBe ReadResult.Lost
    db.second.read(live, Some(revision)) shouldBe ReadResult.Unchanged(revision)
    db.first.send(Write(live, revision, Id.TopLevel, edit)) shouldBe Changed(revision + 1)
    db.at(19)
    db.second.read(live, None) shouldBe ReadResult.Lost
  }

  "View ownership" should "fence a stalled write after release and recovery within one epoch" in {
    val db    = open(limits)
    val lease = db.first.register()
    val page  = db.first.publish(lease)
    val (old, revision) = claimed(db.first.send(Claim(lease, page, Discard)))
    val pending = db.first.queue(Write(old, revision, Id.TopLevel, edit))
    db.second.send(Release(old, keep)) shouldBe Released
    db.first.send(Claim(lease, page, Discard)) shouldBe Rejected(Rejection.NotFresh)
    val (next, current) = claimed(db.second.send(Recover(lease, page, Discard)))
    next.acquisition should not be old.acquisition
    db.first.commit(pending) shouldBe Rejected(Rejection.Lost)
    db.first.send(Release(old, Discard)) shouldBe Rejected(Rejection.Lost)
    db.first.read(old, None) shouldBe ReadResult.Lost
    db.second.read(next, None) shouldBe ReadResult.Snapshot(current, Map(Id.TopLevel -> initial))
  }

  it should "reset children only at a successful root-only recovery and never on replay" in {
    val db = open(limits.copy(nodesPerPage = 2, bytesPerPage = 3))
    val lease = db.first.register()
    val page = db.first.publish(lease)
    val child = Id("1_2")
    val (first, original) = claimed(db.first.send(Claim(lease, page, keep)))
    db.first.send(Write(first, original, child, edit)) shouldBe Changed(original + 1)
    db.first.send(Release(first, keep)) shouldBe Released
    val rootOnly = Recover(lease, page, keep, RecoveryScope.RootOnly)
    val cancelled = db.first.queue(rootOnly)
    db.first.cancel(cancelled) shouldBe Rejected(Rejection.Cancelled)
    val stale = db.first.queue(rootOnly)
    val (second, full) = claimed(db.second.send(Recover(lease, page, keep)))
    db.second.send(Release(second, keep)) shouldBe Released
    db.first.commit(stale) shouldBe Rejected(Rejection.Stale)
    val (third, retained) = claimed(db.first.send(Recover(lease, page, keep)))
    retained shouldBe full + 1
    db.second.read(third, None) shouldBe ReadResult.Snapshot(retained, Map(Id.TopLevel -> initial, child -> edit))
    db.first.send(Release(third, keep)) shouldBe Released

    val recovery = db.first.queue(rootOnly)
    val (next, revision) = claimed(db.second.commit(recovery))
    revision shouldBe retained + 1
    db.second.read(next, Some(retained)) shouldBe ReadResult.Snapshot(revision, Map(Id.TopLevel -> initial))
    val replacement = Id("1_3")
    db.first.send(Write(next, revision, replacement, edit)) shouldBe Changed(revision + 1)
    db.second.commit(recovery) shouldBe Claimed(next, revision)
    db.first.read(next, None) shouldBe ReadResult.Snapshot(revision + 1, Map(Id.TopLevel -> initial, replacement -> edit))
  }

  it should "refuse an earlier recovery after a second retirement of the same page with no intervening edit" in {
    val db    = open(limits)
    val lease = db.first.register()
    val page  = db.first.publish(lease)
    val (first, revision) = claimed(db.first.send(Claim(lease, page, keep)))
    db.first.send(Release(first, keep)) shouldBe Released
    val late = db.first.queue(Recover(lease, page, keep))
    val (second, _) = claimed(db.second.send(Recover(lease, page, keep)))
    db.second.send(Release(second, keep)) shouldBe Released
    db.first.commit(late) shouldBe Rejected(Rejection.Stale)
    val (third, _) = claimed(db.second.send(Recover(lease, page, keep)))
    db.second.send(Release(third, keep)) shouldBe Released
    db.at(4)
    // Same page and deadline as the first retirement, but a different retained revision.
    db.first.send(Expire(ExpiryCandidate.Retained(page, revision, 4))) shouldBe Rejected(Rejection.Stale)
    db.first.send(Expire(db.first.expiredCandidates(1).head)) shouldBe Released
    db.second.send(Recover(lease, page, keep)) shouldBe Rejected(Rejection.Missing)
  }

  it should "preserve a new generation across both a late release and a replay of the first release" in {
    val db    = open(limits)
    val lease = db.first.register()
    val (old, _) = claimed(db.first.send(Claim(lease, db.first.publish(lease), Discard)))
    val first = db.first.queue(Release(old, Discard))
    val late  = db.second.queue(Release(old, Discard))
    db.first.commit(first) shouldBe Released
    val (next, revision) = claimed(db.second.send(Claim(lease, db.second.publish(lease), Discard)))
    next.page.generation should not be old.page.generation
    db.second.commit(late) shouldBe Rejected(Rejection.Lost)
    db.second.commit(first) shouldBe Released
    db.first.read(next, None) shouldBe ReadResult.Snapshot(revision, Map(Id.TopLevel -> initial))
  }

  it should "retain a committed edit when its reply is lost and release was already submitted" in {
    val db    = open(limits)
    val lease = db.first.register()
    val page  = db.first.publish(lease)
    val (old, revision) = claimed(db.first.send(Claim(lease, page, Discard)))
    val write   = db.first.queue(Write(old, revision, Id.TopLevel, edit))
    val release = db.second.queue(Release(old, keep))
    db.first.commit(write)
    db.second.commit(release) shouldBe Released
    val (next, current) = claimed(db.second.send(Recover(lease, page, Discard)))
    db.second.resolve(write) shouldBe Changed(revision + 1)
    db.first.commit(write) shouldBe Changed(revision + 1)
    db.first.read(old, None) shouldBe ReadResult.Lost
    db.second.read(next, None) shouldBe ReadResult.Snapshot(current, Map(Id.TopLevel -> edit))
  }

  it should "reject a stale delete, keep historical reads immutable and distinguish empty from missing" in {
    val db    = open(limits)
    val lease = db.first.register()
    val (owner, revision) = claimed(db.first.send(Claim(lease, db.first.publish(lease), Discard)))
    val earlier = db.first.read(owner, None)
    val delete  = db.first.queue(Delete(owner, revision, Id.TopLevel))
    db.second.send(Write(owner, revision, Id.TopLevel, edit)) shouldBe Changed(revision + 1)
    db.first.commit(delete) shouldBe Rejected(Rejection.Stale)
    earlier shouldBe ReadResult.Snapshot(revision, Map(Id.TopLevel -> initial))
    db.first.read(owner, Some(revision)) shouldBe ReadResult.Snapshot(revision + 1, Map(Id.TopLevel -> edit))
    db.first.send(Delete(owner, revision + 1, Id.TopLevel)) shouldBe Changed(revision + 2)
    db.second.read(owner, None) shouldBe ReadResult.Snapshot(revision + 2, Map.empty)
    db.first.send(Release(owner, Discard)) shouldBe Released
    db.second.read(owner, None) shouldBe ReadResult.Lost
  }

  "Capacity refusal" should "preserve live views and keep unclaimed and retained space separate" in {
    val db = open(limits.copy(instances = 1, unclaimed = 1, views = 1))
    val lease = db.first.register()
    db.second.send(Register(InstanceId(new UUID(0, 2)))) shouldBe Rejected(Rejection.Capacity)
    val page = db.first.publish(lease)
    db.second.send(Reserve(lease, other)) shouldBe Rejected(Rejection.Capacity)
    val (owner, _) = claimed(db.first.send(Claim(lease, page, keep)))
    val fresh = db.second.publish(lease, other)
    db.first.send(Release(owner, keep)) shouldBe Released
    db.second.send(Claim(lease, fresh, Discard)) shouldBe Rejected(Rejection.Capacity)
    val (recovered, revision) = claimed(db.second.send(Recover(lease, page, keep)))
    db.first.read(recovered, None) shouldBe ReadResult.Snapshot(revision, Map(Id.TopLevel -> initial))
    db.first.send(Release(recovered, Discard)) shouldBe Released
    claimed(db.second.send(Claim(lease, fresh, Discard)))._1.page shouldBe fresh
  }

  it should "keep the previous snapshot and revision on node or byte overflow" in {
    val db = open(limits.copy(nodesPerPage = 2, bytesPerPage = 3))
    val lease = db.first.register()
    val (owner, rev) = claimed(db.first.send(Claim(lease, db.first.publish(lease), Discard)))
    val node = Id("1_2")
    db.first.admit(Write(owner, rev, node, initial ++ initial)) shouldBe Left(Rejection.Capacity)
    db.first.send(Write(owner, rev, node, initial)) shouldBe Rejected(Rejection.Capacity)
    db.second.send(Write(owner, rev, node, edit)) shouldBe Changed(rev + 1)
    db.first.send(Write(owner, rev + 1, Id("1_3"), Vector.empty)) shouldBe Rejected(Rejection.Capacity)
    db.first.read(owner, None) shouldBe ReadResult.Snapshot(rev + 1, Map(Id.TopLevel -> initial, node -> edit))
  }
}
