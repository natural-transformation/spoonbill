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

  private def accepted[A](result: Either[BrowserSlotError, A]): A =
    result.fold(error => fail(s"Unexpected slot rejection: $error"), identity)

  private def slot(generation: Long, current: Option[UUID], replacement: Option[CeremonyId] = None): BrowserSlot =
    BrowserSlot.reconstitute(generation, current, replacement).getOrElse(fail("Not a slot"))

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
    val pending = slot(3L, Some(sessionA), Some(ceremony))
    pending.activate(sessionB, 3L) shouldBe Left(BrowserSlotError.Denied)
    // The predecessor's ordinary authority ended when the replacement
    // committed; the slot keeps its id and generation only for the handoff.
    pending.holds(3L, Some(sessionA)) shouldBe true
    accepted(pending.retire) shouldBe slot(4L, None)
  }

  it should "activate only the committed handoff for the locked slot and its predecessor" in {
    val now     = Instant.EPOCH
    val expires = now.plusSeconds(1)
    val pending = slot(3L, Some(sessionA), Some(ceremony))
    pending.activateReplacement(ceremony, 3L, sessionA, sessionB, expires, now) shouldBe Right(slot(4L, Some(sessionB)))
    pending.activateReplacement(CeremonyId(uuid(8)), 3L, sessionA, sessionB, expires, now) shouldBe
      Left(BrowserSlotError.Denied)
    pending.activateReplacement(ceremony, 2L, sessionA, sessionB, expires, now) shouldBe Left(BrowserSlotError.Denied)
    pending.activateReplacement(ceremony, 3L, uuid(9), sessionB, expires, now) shouldBe Left(BrowserSlotError.Denied)
    pending.activateReplacement(ceremony, 3L, sessionA, sessionA, expires, now) shouldBe Left(BrowserSlotError.Denied)
    pending.activateReplacement(ceremony, 3L, sessionA, null, expires, now) shouldBe Left(BrowserSlotError.Denied)
    pending.activateReplacement(ceremony, 3L, sessionA, sessionB, expires, expires) shouldBe
      Left(BrowserSlotError.Expired)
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

  "Reconstituting a slot" should "accept only values that a slot can reach" in {
    BrowserSlot.reconstitute(0L, None, None) shouldBe Some(fresh)
    BrowserSlot.reconstitute(3L, Some(sessionA), Some(ceremony)).map(_.replacement) shouldBe Some(Some(ceremony))
    BrowserSlot.reconstitute(-1L, None, None) shouldBe None
    // A replacement is reserved only for a current predecessor.
    BrowserSlot.reconstitute(3L, None, Some(ceremony)) shouldBe None
    BrowserSlot.reconstitute(3L, null, None) shouldBe None
    BrowserSlot.reconstitute(3L, None, null) shouldBe None
    BrowserSlot.reconstitute(3L, Some(null), None) shouldBe None
    BrowserSlot.reconstitute(3L, Some(sessionA), Some(null)) shouldBe None
    BrowserSlot.reconstitute(3L, Some(sessionA), Some(CeremonyId(null))) shouldBe None
  }

  it should "refuse generations that no transition reaches" in {
    // Every activation advances from an anonymous slot, so a current session is never at generation 0.
    BrowserSlot.reconstitute(0L, Some(sessionA), None) shouldBe None
    BrowserSlot.reconstitute(1L, Some(sessionA), None).map(_.generation) shouldBe Some(1L)
    // No replacement is reserved at the last generation; such a slot could neither activate nor retire.
    BrowserSlot.reconstitute(Long.MaxValue, Some(sessionA), Some(ceremony)) shouldBe None
    BrowserSlot.reconstitute(Long.MaxValue - 1L, Some(sessionA), Some(ceremony)).map(_.generation) shouldBe
      Some(Long.MaxValue - 1L)
    BrowserSlot.reconstitute(Long.MaxValue, Some(sessionA), None).map(_.generation) shouldBe Some(Long.MaxValue)
    BrowserSlot.reconstitute(Long.MaxValue, None, None).map(_.generation) shouldBe Some(Long.MaxValue)
  }

  it should "leave no public path around the rules" in {
    // Scala code cannot call apply or copy; each refused snippet has a control
    // that differs only in the private member.
    import scala.compiletime.testing.typeChecks
    typeChecks("""BrowserSlot(-1L, None, None)""") shouldBe false
    typeChecks("""BrowserSlot.reconstitute(-1L, None, None)""") shouldBe true
    typeChecks("""BrowserSlot.initial(0L).copy(generation = -1L)""") shouldBe false
    typeChecks("""BrowserSlot.initial(0L).generation""") shouldBe true
    // The case-class mirror's fromProduct is public, even to Scala code.
    BrowserSlot.fromProduct((3L, Some(sessionA), Some(ceremony))) shouldBe slot(3L, Some(sessionA), Some(ceremony))
    an[IllegalArgumentException] should be thrownBy BrowserSlot.fromProduct((3L, None, Some(ceremony)))
    // Scala's private constructor is public in bytecode, so Java code can call it.
    val constructor = classOf[BrowserSlot].getDeclaredConstructors.head
    constructor.setAccessible(true)
    constructor.newInstance(Long.box(2L), Some(sessionA), None) shouldBe slot(2L, Some(sessionA))
    val refused = intercept[java.lang.reflect.InvocationTargetException](
      constructor.newInstance(Long.box(-1L), None, None)
    )
    refused.getCause shouldBe an[IllegalArgumentException]
  }
}
