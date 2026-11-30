package spoonbill.core.auth

import java.time.Instant
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.core.security.Sha256Digest

class BrowserCeremonyRecordSpec extends AnyFlatSpec with Matchers {
  private val time    = Instant.parse("2026-10-11T00:00:00Z")
  private val binding = Sha256Digest.ofUtf8("binding")
  private val record =
    BrowserCeremonyRecord.begin(
      CeremonyId(new UUID(0L, 1L)),
      new UUID(0L, 2L),
      binding,
      3L,
      "login",
      time.plusSeconds(60)
    )
  private val challenge = BrowserChallenge("subject", 7L, 2L, "factor")
  private def accepted[A](value: Either[BrowserCeremonyError, A]): A =
    value.fold(error => fail(s"Unexpected rejection: $error"), identity)

  "Pure ceremony decisions" should "validate exact authority and reject the expiry boundary deterministically" in {
    (1 to 10).foreach { _ =>
      record.validate(binding, 3L, "login", time) shouldBe Right(())
      record.validate(Sha256Digest.ofUtf8("other binding"), 3L, "login", time) shouldBe Left(BrowserCeremonyError.Denied)
      record.validate(binding, 4L, "login", time) shouldBe Left(BrowserCeremonyError.Denied)
      record.validate(binding, 3L, "reset", time) shouldBe Left(BrowserCeremonyError.Denied)
      record.validate(binding, 3L, "login", record.expiresAt) shouldBe Left(BrowserCeremonyError.Expired)
    }
    // A missing time is past the deadline.
    record.validate(binding, 3L, "login", null) shouldBe Left(BrowserCeremonyError.Expired)
    record.phase shouldBe BrowserCeremonyPhase.Begun
    record.challenge shouldBe None
  }

  it should "refuse a missing binding key, both in the record and in a presented binding" in {
    an[IllegalArgumentException] should be thrownBy record.copy(bindingKey = null)
    record.validate(null, 3L, "login", time) shouldBe Left(BrowserCeremonyError.Denied)
  }

  it should "bind a challenge once without modifying the original or refreshing captured facts" in {
    val bound = accepted(record.bind(challenge))
    bound.id shouldBe record.id
    bound.generation shouldBe record.generation
    bound.expiresAt shouldBe record.expiresAt
    bound.challenge shouldBe Some(challenge)
    bound.bind(challenge) shouldBe Left(BrowserCeremonyError.Used)
    bound.bind(challenge.copy(subject = "other")) shouldBe Left(BrowserCeremonyError.Used)
    // A missing challenge is refused as a decision, never thrown.
    record.bind(null) shouldBe Left(BrowserCeremonyError.Denied)
    record.challenge shouldBe None
  }

  it should "require admission before commit and preserve terminal positive and negative fences" in {
    record.committed shouldBe Left(BrowserCeremonyError.Used)
    val admitted = accepted(accepted(record.bind(challenge)).admit)
    admitted.admit shouldBe Left(BrowserCeremonyError.Used)
    val committed = accepted(admitted.committed)
    committed.phase shouldBe BrowserCeremonyPhase.Committed
    committed.reconciled shouldBe committed
    committed.admit shouldBe Left(BrowserCeremonyError.Used)
    Vector(record, admitted, record.reconciled).foreach { value =>
      val negative = value.reconciled
      negative.phase shouldBe BrowserCeremonyPhase.NotCommitted
      negative.admit shouldBe Left(BrowserCeremonyError.Used)
      negative.committed shouldBe Left(BrowserCeremonyError.Used)
      negative.reconciled shouldBe negative
    }
  }

  "Reconstituting a ceremony record" should "accept only values that a ceremony reaches" in {
    import BrowserCeremonyPhase.*
    def rebuilt(
      id: CeremonyId = record.id,
      completion: UUID = record.completionId,
      key: Sha256Digest = binding,
      generation: Long = 3L,
      purpose: String = "login",
      expiresAt: Instant = record.expiresAt,
      challenge: Option[BrowserChallenge] = None,
      phase: BrowserCeremonyPhase = Begun
    ) = BrowserCeremonyRecord.reconstitute(id, completion, key, generation, purpose, expiresAt, challenge, phase)
    rebuilt() shouldBe Some(record)
    val committed = accepted(accepted(accepted(record.bind(challenge)).admit).committed)
    rebuilt(challenge = Some(challenge), phase = Committed) shouldBe Some(committed)
    // Admission may follow a challenge or not, and every later phase keeps what admission had.
    for (phase <- Vector(Admitted, Committed, NotCommitted); value <- Vector(None, Some(challenge)))
      rebuilt(challenge = value, phase = phase).map(_.phase) shouldBe Some(phase)
    // Only binding a challenge moves a begun ceremony to challenged.
    rebuilt(challenge = Some(challenge), phase = Begun) shouldBe None
    rebuilt(challenge = None, phase = Challenged) shouldBe None
    rebuilt(challenge = Some(challenge), phase = Challenged).map(_.phase) shouldBe Some(Challenged)
    rebuilt(purpose = "p" * 96).map(_.purpose.length) shouldBe Some(96)
    Vector(
      rebuilt(id = null),
      rebuilt(id = CeremonyId(null)),
      rebuilt(completion = null),
      rebuilt(key = null),
      rebuilt(generation = -1L),
      rebuilt(purpose = null),
      rebuilt(purpose = ""),
      rebuilt(purpose = "p" * 97),
      rebuilt(expiresAt = null),
      rebuilt(challenge = null),
      rebuilt(challenge = Some(null)),
      rebuilt(phase = null)
    ).foreach(_ shouldBe None)
  }

  it should "check the same rules when built by the mirror or the JVM constructor" in {
    val challenged = accepted(record.bind(challenge))
    // The case-class mirror's fromProduct is public, even to Scala code.
    BrowserCeremonyRecord.fromProduct(challenged) shouldBe challenged
    an[IllegalArgumentException] should be thrownBy BrowserCeremonyRecord.fromProduct(
      (
        record.id,
        record.completionId,
        binding,
        3L,
        "login",
        record.expiresAt,
        Some(challenge),
        BrowserCeremonyPhase.Begun
      )
    )
    // Scala's private constructor is public in bytecode, so Java code can call it.
    val constructor = classOf[BrowserCeremonyRecord].getDeclaredConstructors.head
    constructor.setAccessible(true)
    constructor.newInstance(challenged.productIterator.map(_.asInstanceOf[AnyRef]).toSeq*) shouldBe challenged
    val refused = intercept[java.lang.reflect.InvocationTargetException](
      constructor.newInstance(
        record.id,
        record.completionId,
        binding,
        Long.box(3L),
        "login",
        record.expiresAt,
        None,
        BrowserCeremonyPhase.Challenged
      )
    )
    refused.getCause shouldBe an[IllegalArgumentException]
  }
}
