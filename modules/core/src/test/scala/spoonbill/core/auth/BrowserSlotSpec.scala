package spoonbill.core.auth

import java.time.Instant
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class BrowserSlotSpec extends AnyFlatSpec with Matchers {
  private def uuid(n: Long): UUID = new UUID(0L, n)
  private val sessionA            = uuid(5)
  private val sessionB            = uuid(6)
  private val ceremony            = CeremonyId(uuid(7))
  private val fresh               = BrowserSlot.initial(0L)
  private val now                 = Instant.EPOCH
  private val expires             = now.plusSeconds(1)
  private val held                = SlotReservation(ceremony, sessionB, expires)

  private def accepted[A](result: Either[BrowserSlotError, A]): A =
    result.fold(error => fail(s"Unexpected slot rejection: $error"), identity)

  private def slot(generation: Long, current: Option[UUID], reservation: Option[SlotReservation] = None): BrowserSlot =
    BrowserSlot.reconstitute(generation, current, reservation).getOrElse(fail("Not a slot"))

  "A browser slot" should "choose the first activation regardless of preparation or cookie response order" in {
    // Both sessions were prepared at generation 0; B's atomic decision commits first.
    val activated = accepted(fresh.activate(sessionB, 0L))
    activated shouldBe slot(1L, Some(sessionB))
    activated.activate(sessionA, 0L) shouldBe Left(BrowserSlotError.Denied)
    // A replay never installs a competing session. Providers answer it from
    // the session record's active generation, before they ask the slot.
    activated.activate(sessionB, 0L) shouldBe Left(BrowserSlotError.Denied)
    // A delayed cookie cannot establish authority even if it overwrites B's browser cookie.
    activated.holds(1L, Some(sessionA)) shouldBe false
    activated.holds(1L, Some(sessionB)) shouldBe true
    activated.holds(0L, None) shouldBe false
    fresh.holds(0L, None) shouldBe true
  }

  it should "invalidate prepared completions whether logout wins before or after activation" in {
    val loggedOutBefore = accepted(fresh.retire)
    loggedOutBefore shouldBe slot(1L, None)
    loggedOutBefore.activate(sessionA, 0L) shouldBe Left(BrowserSlotError.Denied)
    loggedOutBefore.activate(sessionB, 0L) shouldBe Left(BrowserSlotError.Denied)
    val activated      = accepted(fresh.activate(sessionA, 0L))
    val loggedOutAfter = accepted(activated.retire)
    loggedOutAfter shouldBe slot(2L, None)
    loggedOutAfter.activate(sessionA, 0L) shouldBe Left(BrowserSlotError.Denied)
    loggedOutAfter.holds(activated.generation, Some(sessionA)) shouldBe false
    // Even at the current generation, the logged-out session is no longer the slot's session.
    loggedOutAfter.holds(loggedOutAfter.generation, Some(sessionA)) shouldBe false
  }

  it should "allow deliberate replacement only at the current generation" in {
    val first  = accepted(fresh.activate(sessionA, 0L))
    val second = accepted(first.activate(sessionB, first.generation))
    second shouldBe slot(2L, Some(sessionB))
    second.activate(sessionA, 0L) shouldBe Left(BrowserSlotError.Denied)
    second.holds(first.generation, Some(sessionA)) shouldBe false
  }

  it should "retire a pending replacement without restoring its predecessor" in {
    val pending = slot(3L, Some(sessionA), Some(held))
    pending.activate(sessionB, 3L) shouldBe Left(BrowserSlotError.Denied)
    // The predecessor's ordinary authority ended when the replacement
    // committed; the slot keeps its id and generation only for the handoff.
    pending.holds(3L, Some(sessionA)) shouldBe true
    pending.current shouldBe Some(sessionA)
    pending.reservation shouldBe Some(held)
    pending.replacement shouldBe Some(ceremony)
    accepted(pending.retire) shouldBe slot(4L, None)
  }

  it should "activate only the committed handoff for the locked slot and its predecessor" in {
    val pending = slot(3L, Some(sessionA), Some(held))
    pending.activateReplacement(ceremony, 3L, sessionA, sessionB, now) shouldBe Right(slot(4L, Some(sessionB)))
    pending.activateReplacement(CeremonyId(uuid(8)), 3L, sessionA, sessionB, now) shouldBe
      Left(BrowserSlotError.Denied)
    pending.activateReplacement(ceremony, 2L, sessionA, sessionB, now) shouldBe Left(BrowserSlotError.Denied)
    pending.activateReplacement(ceremony, 3L, uuid(9), sessionB, now) shouldBe Left(BrowserSlotError.Denied)
    // The slot holds its successor: another one is denied, also the predecessor itself.
    pending.activateReplacement(ceremony, 3L, sessionA, uuid(9), now) shouldBe Left(BrowserSlotError.Denied)
    pending.activateReplacement(ceremony, 3L, sessionA, sessionA, now) shouldBe Left(BrowserSlotError.Denied)
    pending.activateReplacement(ceremony, 3L, sessionA, null, now) shouldBe Left(BrowserSlotError.Denied)
    pending.activateReplacement(null, 3L, sessionA, sessionB, now) shouldBe Left(BrowserSlotError.Denied)
    pending.activateReplacement(ceremony, 3L, null, sessionB, now) shouldBe Left(BrowserSlotError.Denied)
    // The slot's own deadline decides; a missing time is past it.
    pending.activateReplacement(ceremony, 3L, sessionA, sessionB, expires) shouldBe Left(BrowserSlotError.Expired)
    pending.activateReplacement(ceremony, 3L, sessionA, sessionB, null) shouldBe Left(BrowserSlotError.Expired)
  }

  it should "deny a late presentation that names another handoff before it reads the deadline" in {
    val pending = slot(3L, Some(sessionA), Some(held))
    // The deadline is the slot's, so it is read only once the slot is known to hold this handoff.
    pending.activateReplacement(CeremonyId(uuid(8)), 3L, sessionA, sessionB, expires) shouldBe
      Left(BrowserSlotError.Denied)
    pending.activateReplacement(ceremony, 2L, sessionA, sessionB, expires) shouldBe Left(BrowserSlotError.Denied)
    pending.activateReplacement(ceremony, 3L, uuid(9), sessionB, expires) shouldBe Left(BrowserSlotError.Denied)
    pending.activateReplacement(ceremony, 3L, sessionA, uuid(9), expires) shouldBe Left(BrowserSlotError.Denied)
    // A slot that no replacement holds has no deadline to read.
    slot(3L, Some(sessionA)).activateReplacement(ceremony, 3L, sessionA, sessionB, expires) shouldBe
      Left(BrowserSlotError.Denied)
  }

  it should "start a new binding at the provider's floor" in {
    BrowserSlot.initial(9L) shouldBe slot(9L, None)
    an[IllegalArgumentException] should be thrownBy BrowserSlot.initial(-1L)
  }

  it should "never wrap a generation" in {
    val exhausted = slot(Long.MaxValue, Some(sessionA))
    exhausted.activate(sessionB, Long.MaxValue) shouldBe Left(BrowserSlotError.Exhausted)
    exhausted.retire shouldBe Left(BrowserSlotError.Exhausted)
    // A stale decision is denied before the generation is considered.
    exhausted.activate(sessionB, 0L) shouldBe Left(BrowserSlotError.Denied)
    accepted(slot(Long.MaxValue - 1L, None).retire) shouldBe slot(Long.MaxValue, None)
  }

  it should "deny a missing session rather than store it" in {
    fresh.activate(null, 0L) shouldBe Left(BrowserSlotError.Denied)
  }

  "A slot reservation" should "hold no missing value" in {
    an[IllegalArgumentException] should be thrownBy SlotReservation(null, sessionB, expires)
    // A ceremony id without its id is no ceremony id: its own constructor refuses it.
    an[IllegalArgumentException] should be thrownBy CeremonyId(null)
    an[IllegalArgumentException] should be thrownBy SlotReservation(ceremony, null, expires)
    an[IllegalArgumentException] should be thrownBy SlotReservation(ceremony, sessionB, null)
    // A stored row is read back as an Option, so that a provider reports it as its own failure.
    SlotReservation.reconstitute(ceremony, sessionB, expires) shouldBe Some(held)
    SlotReservation.reconstitute(null, sessionB, expires) shouldBe None
    CeremonyId.reconstitute(null) shouldBe None
    SlotReservation.reconstitute(ceremony, null, expires) shouldBe None
    SlotReservation.reconstitute(ceremony, sessionB, null) shouldBe None
  }

  "Reconstituting a slot" should "accept only values that a slot can reach" in {
    BrowserSlot.reconstitute(0L, None, None) shouldBe Some(fresh)
    BrowserSlot.reconstitute(3L, Some(sessionA), Some(held)).map(_.state) shouldBe
      Some(BrowserSlotState.Reserved(sessionA, held))
    BrowserSlot.reconstitute(-1L, None, None) shouldBe None
    // A replacement is reserved only for a current predecessor, and never for the predecessor itself.
    BrowserSlot.reconstitute(3L, None, Some(held)) shouldBe None
    BrowserSlot.reconstitute(3L, Some(sessionB), Some(held)) shouldBe None
    BrowserSlot.reconstitute(3L, null, None) shouldBe None
    BrowserSlot.reconstitute(3L, None, null) shouldBe None
    BrowserSlot.reconstitute(3L, Some(null), None) shouldBe None
    BrowserSlot.reconstitute(3L, Some(sessionA), Some(null)) shouldBe None
  }

  it should "refuse generations that no transition reaches" in {
    // Every activation advances from an anonymous slot, so a current session is never at generation 0.
    BrowserSlot.reconstitute(0L, Some(sessionA), None) shouldBe None
    BrowserSlot.reconstitute(1L, Some(sessionA), None).map(_.generation) shouldBe Some(1L)
    // No replacement is reserved at the last generation; such a slot could neither activate nor retire.
    BrowserSlot.reconstitute(Long.MaxValue, Some(sessionA), Some(held)) shouldBe None
    BrowserSlot.reconstitute(Long.MaxValue - 1L, Some(sessionA), Some(held)).map(_.generation) shouldBe
      Some(Long.MaxValue - 1L)
    BrowserSlot.reconstitute(Long.MaxValue, Some(sessionA), None).map(_.generation) shouldBe Some(Long.MaxValue)
    BrowserSlot.reconstitute(Long.MaxValue, None, None).map(_.generation) shouldBe Some(Long.MaxValue)
  }

  it should "leave no public path around the rules" in {
    // Scala code cannot call apply or copy; each refused snippet has a control
    // that differs only in the private member.
    import scala.compiletime.testing.typeChecks
    typeChecks("""BrowserSlot(-1L, BrowserSlotState.Anonymous)""") shouldBe false
    typeChecks("""BrowserSlot.reconstitute(-1L, None, None)""") shouldBe true
    typeChecks("""BrowserSlot.initial(0L).copy(generation = -1L)""") shouldBe false
    typeChecks("""BrowserSlot.initial(0L).generation""") shouldBe true
    // The case-class mirror's fromProduct is public, even to Scala code.
    val reserved = BrowserSlotState.Reserved(sessionA, held)
    BrowserSlot.fromProduct((3L, reserved)) shouldBe slot(3L, Some(sessionA), Some(held))
    Vector[BrowserSlotState](
      null,
      BrowserSlotState.Active(null),
      BrowserSlotState.Reserved(null, held),
      BrowserSlotState.Reserved(sessionA, null),
      BrowserSlotState.Reserved(sessionB, held)
    ).foreach { state =>
      an[IllegalArgumentException] should be thrownBy BrowserSlot.fromProduct((3L, state))
    }
    // Scala's private constructor is public in bytecode, so Java code can call it.
    val constructor = classOf[BrowserSlot].getDeclaredConstructors.head
    constructor.setAccessible(true)
    constructor.newInstance(Long.box(2L), BrowserSlotState.Active(sessionA)) shouldBe slot(2L, Some(sessionA))
    val refused = intercept[java.lang.reflect.InvocationTargetException](
      constructor.newInstance(Long.box(-1L), BrowserSlotState.Anonymous)
    )
    refused.getCause shouldBe an[IllegalArgumentException]
  }
}
