package spoonbill.core.sensitive

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, InvalidObjectException, ObjectInputStream, ObjectOutputStream, ObjectStreamClass}
import java.time.Instant
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.core.security.Identifiers.ConnectionId

class SensitivePresentationSpec extends AnyFlatSpec with Matchers {
  private def accepted[A](result: Either[SensitiveError, A]): A = result.fold(error => fail(error.toString), identity)
  private val now = Instant.parse("2026-10-06T10:00:00Z")
  private val deadline = now.plusSeconds(60)
  private val purpose = accepted(Purpose.parse("mfa.recovery-codes"))
  private def binding = PresentationBinding(ConnectionId.fromUuid(UUID.randomUUID()),
    accepted(RegionId.parse("mfa-output")), PresentationId.fromUuid(UUID.randomUUID()), Audience.fromUuid(UUID.randomUUID()))
  private def prepared = accepted(SensitivePresentation.prepare(binding, purpose, now, deadline))

  "Sensitive presentation lifecycle" should "acknowledge only an emitted exact presentation without claiming human disclosure" in {
    val initial = prepared
    initial.acknowledge(initial.binding, now) shouldBe Left(SensitiveError.InvalidTransition)
    val emitted = accepted(initial.emitted(initial.binding, now))
    emitted.emitted(initial.binding, now) shouldBe Left(SensitiveError.InvalidTransition)
    val acknowledged = accepted(emitted.acknowledge(initial.binding, now.plusSeconds(1)))
    acknowledged.phase shouldBe PresentationPhase.BrowserAcknowledged
    accepted(acknowledged.acknowledge(initial.binding, now.plusSeconds(2))) shouldBe acknowledged
    acknowledged.clear(ClearReason.Requested).phase shouldBe
      PresentationPhase.Closed(ClearReason.Requested, DisclosureOutcome.BrowserProcessed)
  }

  it should "reject another connection, region, presentation or freshly changed audience" in {
    val initial = prepared
    val emitted = accepted(initial.emitted(initial.binding, now))
    val owner = initial.binding
    Vector(owner.copy(connectionId = binding.connectionId),
      owner.copy(regionId = accepted(RegionId.parse("another-region"))),
      owner.copy(presentationId = binding.presentationId), owner.copy(audience = binding.audience)).foreach { wrong =>
      initial.emitted(wrong, now) shouldBe Left(SensitiveError.WrongBinding)
      emitted.acknowledge(wrong, now) shouldBe Left(SensitiveError.WrongBinding)
    }
  }

  it should "preserve uncertain disclosure across disconnect, revocation, navigation and replacement" in {
    val initial = prepared
    val emitted = accepted(initial.emitted(initial.binding, now))
    Vector(ClearReason.Disconnected, ClearReason.Revoked, ClearReason.Navigation, ClearReason.Replaced,
      ClearReason.DeliveryFailed).foreach { reason =>
      initial.clear(reason).phase shouldBe PresentationPhase.Closed(reason, DisclosureOutcome.NotSent)
      val closed = emitted.clear(reason)
      closed.phase shouldBe PresentationPhase.Closed(reason, DisclosureOutcome.Uncertain)
      closed.acknowledge(initial.binding, now) shouldBe Left(SensitiveError.Closed)
      closed.emitted(initial.binding, now) shouldBe Left(SensitiveError.Closed)
      closed.clear(ClearReason.Requested) shouldBe closed
    }
  }

  it should "enforce the deadline without replaying expired or replaced presentations" in {
    val initial = prepared
    initial.emitted(initial.binding, now.minusNanos(1)) shouldBe Left(SensitiveError.DeadlineExceeded)
    initial.emitted(initial.binding, deadline) shouldBe Left(SensitiveError.DeadlineExceeded)
    initial.expire(deadline.minusNanos(1)) shouldBe Left(SensitiveError.NotExpired)
    accepted(initial.expire(deadline)).phase shouldBe PresentationPhase.Closed(ClearReason.Expired, DisclosureOutcome.NotSent)
    val emitted = accepted(initial.emitted(initial.binding, now))
    emitted.acknowledge(initial.binding, deadline) shouldBe Left(SensitiveError.DeadlineExceeded)
    accepted(emitted.expire(deadline)).phase shouldBe PresentationPhase.Closed(ClearReason.Expired, DisclosureOutcome.Uncertain)
    // A missing time is past the deadline: it admits no transition and expires the presentation.
    initial.emitted(initial.binding, null) shouldBe Left(SensitiveError.DeadlineExceeded)
    emitted.acknowledge(initial.binding, null) shouldBe Left(SensitiveError.DeadlineExceeded)
    accepted(emitted.expire(null)).phase shouldBe
      PresentationPhase.Closed(ClearReason.Expired, DisclosureOutcome.Uncertain)
    val replacement = prepared
    replacement.acknowledge(initial.binding, now) shouldBe Left(SensitiveError.WrongBinding)
  }

  it should "require a positive bounded lifetime and bounded non-secret names" in {
    SensitivePresentation.prepare(binding, purpose, now, now) shouldBe Left(SensitiveError.InvalidDeadline)
    SensitivePresentation.prepare(binding, purpose, now, now.plusSeconds(301)) shouldBe Left(SensitiveError.InvalidDeadline)
    SensitivePresentation.prepare(binding, purpose, now, now.plusSeconds(300)).isRight shouldBe true
    RegionId.parse("bad/name") shouldBe Left(SensitiveError.InvalidName)
    Purpose.parse("x" * 65) shouldBe Left(SensitiveError.InvalidName)
    prepared.toString shouldBe "SensitivePresentation(<metadata>)"
  }

  it should "refuse a missing binding, purpose or time instead of storing it" in {
    val whole = binding
    Vector(
      null,
      whole.copy(connectionId = ConnectionId.fromUuid(null)),
      whole.copy(regionId = null),
      whole.copy(presentationId = PresentationId.fromUuid(null)),
      whole.copy(audience = Audience.fromUuid(null))
    ).foreach { missing =>
      SensitivePresentation.prepare(missing, purpose, now, deadline) shouldBe Left(SensitiveError.WrongBinding)
    }
    // As Purpose.parse(null) is.
    SensitivePresentation.prepare(whole, null, now, deadline) shouldBe
      Left(SensitiveError.InvalidName)
    SensitivePresentation.prepare(whole, purpose, null, deadline) shouldBe Left(SensitiveError.InvalidDeadline)
    SensitivePresentation.prepare(whole, purpose, now, null) shouldBe Left(SensitiveError.InvalidDeadline)
  }

  it should "check the same rules when JVM code calls the constructor" in {
    // Scala's private constructor is public in bytecode, so Java code can call it.
    val constructor = classOf[SensitivePresentation].getDeclaredConstructors.head
    constructor.setAccessible(true)
    val whole = binding
    def build(arguments: Any*) = constructor.newInstance(arguments.map(_.asInstanceOf[AnyRef])*)
    build(whole, purpose, now, deadline, PresentationPhase.Prepared).asInstanceOf[SensitivePresentation]
      .binding shouldBe whole
    Vector(
      Vector(null, purpose, now, deadline, PresentationPhase.Prepared),
      Vector(whole, null, now, deadline, PresentationPhase.Prepared),
      Vector(whole, purpose, null, deadline, PresentationPhase.Prepared),
      Vector(whole, purpose, now, now, PresentationPhase.Prepared),
      Vector(whole, purpose, now, deadline, null),
      // A closed phase keeps its reason and its outcome.
      Vector(whole, purpose, now, deadline, PresentationPhase.Closed(null, DisclosureOutcome.NotSent)),
      Vector(whole, purpose, now, deadline, PresentationPhase.Closed(ClearReason.Requested, null))
    ).foreach { arguments =>
      val refused = intercept[java.lang.reflect.InvocationTargetException](build(arguments*))
      refused.getCause shouldBe an[IllegalArgumentException]
    }
  }

  it should "refuse to clear with a missing reason, also once closed" in {
    val initial = prepared
    an[IllegalArgumentException] should be thrownBy initial.clear(null)
    an[IllegalArgumentException] should be thrownBy initial.clear(ClearReason.Requested).clear(null)
    initial.phase shouldBe PresentationPhase.Prepared
  }

  "A region id and a purpose" should "refuse a name that parse refuses when JVM code calls the constructor" in {
    // Scala's private constructor is public in bytecode, so Java code can call it.
    Vector(classOf[RegionId], classOf[Purpose]).foreach { kind =>
      val constructor = kind.getDeclaredConstructors.head
      constructor.setAccessible(true)
      def build(name: String) = constructor.newInstance(Array[AnyRef](name)*)
      build("mfa.recovery-codes").toString shouldBe "mfa.recovery-codes"
      Vector[String](null, "", "BAD\nNAME", "bad/name", "x" * 65).foreach { name =>
        val refused = intercept[java.lang.reflect.InvocationTargetException](build(name))
        refused.getCause shouldBe an[IllegalArgumentException]
      }
    }
  }

  it should "not be made from a string by a cast" in {
    // Both were opaque types over String, so a cast passed any text to a presentation.
    a[ClassCastException] should be thrownBy { val forged: RegionId = ("": Any).asInstanceOf[RegionId]; forged }
    a[ClassCastException] should be thrownBy {
      val forged: Purpose = ("BAD\nNAME": Any).asInstanceOf[Purpose]; forged
    }
  }

  it should "compare by name, print the name, and never equal a name of the other kind" in {
    val region = accepted(RegionId.parse("recovery"))
    region shouldBe accepted(RegionId.parse("recovery"))
    region.hashCode shouldBe accepted(RegionId.parse("recovery")).hashCode
    region should not be accepted(RegionId.parse("recovery2"))
    accepted(Purpose.parse("recovery")) shouldBe accepted(Purpose.parse("recovery"))
    accepted(Purpose.parse("recovery")).hashCode shouldBe accepted(Purpose.parse("recovery")).hashCode
    accepted(Purpose.parse("recovery")) should not be accepted(Purpose.parse("recovery2"))
    // Each `equals` refuses what is not a name of its kind: the other kind, the text itself, and null.
    val samePurpose = accepted(Purpose.parse("recovery"))
    region.equals(samePurpose) shouldBe false
    samePurpose.equals(region) shouldBe false
    region.equals("recovery") shouldBe false
    samePurpose.equals("recovery") shouldBe false
    region.equals(null) shouldBe false
    samePurpose.equals(null) shouldBe false
    region.value shouldBe "recovery"
    region.toString shouldBe "recovery"
    s"$purpose" shouldBe "mfa.recovery-codes"
  }

  private val names = Vector[AnyRef](accepted(RegionId.parse("recovery")), accepted(Purpose.parse("recovery")))

  /**
   * The value as Java serialization writes it. `text` gives what is written in
   * the place of the name's own text, as a stream that was changed would hold.
   */
  private def written(value: AnyRef, text: String => String = identity): Array[Byte] = {
    val bytes = new ByteArrayOutputStream()
    val out = new ObjectOutputStream(bytes) {
      enableReplaceObject(true)
      override def replaceObject(part: AnyRef): AnyRef = part match {
        case name: String => text(name)
        case other        => other
      }
    }
    try out.writeObject(value)
    finally out.close()
    bytes.toByteArray
  }

  private def read(data: Array[Byte]): AnyRef = {
    val in = new ObjectInputStream(new ByteArrayInputStream(data))
    try in.readObject()
    finally in.close()
  }

  it should "survive Java serialization, as a state that holds them is written that way" in {
    names.foreach(name => read(written(name)) shouldBe name)
    // A fixed serial version: a change of either class that keeps its one
    // field leaves the stored states readable.
    ObjectStreamClass.lookup(classOf[RegionId]).getSerialVersionUID shouldBe 1L
    ObjectStreamClass.lookup(classOf[Purpose]).getSerialVersionUID shouldBe 1L
  }

  it should "refuse a stream whose name parse refuses, since reading one back runs no constructor" in {
    for {
      name <- names
      text <- Vector[String]("", "BAD\nNAME", null)
    } an[InvalidObjectException] should be thrownBy read(written(name, _ => text))
  }
}
