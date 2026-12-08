package spoonbill.core.security

import Identifiers.*
import Versions.*
import java.lang.reflect.InvocationTargetException
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ViewOwnershipSpec extends AnyFlatSpec with Matchers {
  private def uuid(n: Long): UUID            = new UUID(0L, n)
  private def owner(n: Long): ViewOwnerId    = ViewOwnerId.fromUuid(uuid(n))
  private def epoch(n: Long): ViewOwnershipEpoch = ViewOwnershipEpoch.fromLong(n).toOption.get
  private def key(device: String, session: String): ViewKey =
    ViewKey(DeviceId.fromString(device).get, SessionId.fromString(session).get)
  private val view    = key("device", "view")
  private val binding = Sha256Digest.ofUtf8("binding")
  private val last    = epoch(Long.MaxValue)

  private def accepted[E, A](result: Either[E, A]): A = result.fold(error => fail(s"Unexpected refusal: $error"), identity)
  private def held(at: Long, holder: Long = 1L): ViewOwnership =
    accepted(ViewOwnership.firstClaim(view, binding, epoch(at), owner(holder)))

  "ViewKey.parse" should "read back every key that the factory builds" in {
    Seq(key("device", "view"), key("a", "..."), key("x" * 128, "y" * 60), key("._~-", "-~_."), key("1", "2"))
      .foreach(built => ViewKey.parse(built.value) shouldBe Some(built))
  }

  it should "refuse any other text, among it the colon form of earlier releases" in {
    Seq(
      null,
      "",
      "devicesession",
      "6:deviceview",
      "06,deviceview",
      "+6,deviceview",
      "-1,deviceview",
      "0,deviceview",
      "6,device",
      "20,deviceview",
      "6,device,view",
      "6,device view",
      "128," + "x" * 128 + "y" * 61,
      "6,device.."
    ).foreach(text => ViewKey.parse(text) shouldBe None)
  }

  "A view fence" should "refuse a missing view, a missing owner and an epoch below 1" in {
    // Java code reaches this constructor with any values of its types. A view key is a class that
    // checked itself when it was built, so a missing one is what is left to refuse.
    val constructor = classOf[ViewFence].getConstructors.head
    constructor.newInstance(view, uuid(1), Long.box(1L)) shouldBe ViewFence(view, owner(1), epoch(1))
    Seq[(ViewKey, UUID, Long)](
      (null, uuid(1), 1L),
      (view, null, 1L),
      (view, uuid(1), 0L),
      (view, uuid(1), -1L)
    ).foreach { (view, owner, epoch) =>
      intercept[InvocationTargetException](constructor.newInstance(view, owner, Long.box(epoch))).getCause shouldBe
        an[IllegalArgumentException]
    }
    // A text is no view key: the JVM refuses it before the constructor runs.
    an[IllegalArgumentException] should be thrownBy constructor.newInstance("6,deviceview", uuid(1), Long.box(1L))
    val mirror = summon[deriving.Mirror.ProductOf[ViewFence]]
    a[ClassCastException] should be thrownBy mirror.fromProduct(("6,deviceview", uuid(1), 1L))
    intercept[IllegalArgumentException](mirror.fromProduct((null, uuid(1), 1L)))
    // The mirror unboxes a missing epoch to 0: refused as an explicit 0 is.
    intercept[IllegalArgumentException](mirror.fromProduct((view, uuid(1), null)))
    intercept[IllegalArgumentException](mirror.fromProduct((view, uuid(1), 0L)))
  }

  "ViewOwnership.firstClaim" should "give a fresh view a fence at the persisted floor, including the last epoch" in {
    Seq(1L, 7L, Long.MaxValue).foreach { floor =>
      held(floor).fence shouldBe Right(ViewFence(view, owner(1), epoch(floor)))
    }
  }

  it should "refuse an invalid key, binding, owner or nonpositive floor" in {
    val missingView = null.asInstanceOf[ViewKey]
    val negative    = (-1L).asInstanceOf[ViewOwnershipEpoch]
    ViewOwnership.firstClaim(missingView, binding, last, owner(1)) shouldBe Left(OwnershipError.WrongView)
    ViewOwnership.firstClaim(view, null, last, owner(1)) shouldBe Left(OwnershipError.WrongBinding)
    ViewOwnership.firstClaim(view, binding, last, ViewOwnerId.fromUuid(null)) shouldBe Left(OwnershipError.MissingOwner)
    ViewOwnership.firstClaim(view, binding, epoch(0), owner(1)) shouldBe Left(OwnershipError.StaleEpoch)
    ViewOwnership.firstClaim(view, binding, negative, owner(1)) shouldBe Left(OwnershipError.StaleEpoch)
  }

  "View ownership" should "advance the epoch when acquiring an existing unowned record" in {
    val created = ViewOwnership.create(view, binding, ViewOwnershipEpoch.initial)
    created.epoch shouldBe ViewOwnershipEpoch.initial
    created.owner shouldBe None
    created.fence shouldBe Left(OwnershipError.Unowned)
    val first = accepted(created.acquire(binding, ViewOwnershipEpoch.initial, owner(1)))
    first.fence shouldBe Right(ViewFence(view, owner(1), epoch(1)))
    ViewOwnership.create(view, binding, epoch(7)).acquire(binding, epoch(7), owner(1)).map(_.epoch) shouldBe Right(epoch(8))
  }

  it should "fence a live previous owner after transfer" in {
    val first    = accepted(ViewOwnership.create(view, binding, ViewOwnershipEpoch.initial).acquire(binding, epoch(0), owner(1)))
    val oldFence = accepted(first.fence)
    val second   = accepted(first.acquire(binding, first.epoch, owner(2)))
    second.validate(oldFence) shouldBe Left(OwnershipError.StaleEpoch)
    second.release(oldFence) shouldBe Left(OwnershipError.StaleEpoch)
    second.acquire(binding, first.epoch, owner(1)) shouldBe Left(OwnershipError.StaleEpoch)
    second.validate(accepted(second.fence)) shouldBe Right(())
    second.epoch shouldBe epoch(2)
  }

  it should "be acquired only by its binding, with an owner, at the epoch read" in {
    val record = ViewOwnership.create(view, binding, epoch(3))
    record.acquire(Sha256Digest.ofUtf8("other"), epoch(3), owner(1)) shouldBe Left(OwnershipError.WrongBinding)
    record.acquire(null, epoch(3), owner(1)) shouldBe Left(OwnershipError.WrongBinding)
    record.acquire(binding, epoch(3), ViewOwnerId.fromUuid(null)) shouldBe Left(OwnershipError.MissingOwner)
    record.acquire(binding, epoch(2), owner(1)) shouldBe Left(OwnershipError.StaleEpoch)
    ViewOwnership.create(view, binding, last).acquire(binding, last, owner(1)) shouldBe Left(OwnershipError.EpochExhausted)
  }

  it should "validate only the current owner's fence of this view" in {
    val owned = held(4)
    val fence = accepted(owned.fence)
    owned.validate(fence) shouldBe Right(())
    owned.validate(fence.copy(ownerId = owner(2))) shouldBe Left(OwnershipError.WrongOwner)
    owned.validate(fence.copy(view = key("device", "other"))) shouldBe Left(OwnershipError.WrongView)
    owned.validate(fence.copy(epoch = epoch(5))) shouldBe Left(OwnershipError.StaleEpoch)
    owned.validate(null) shouldBe Left(OwnershipError.WrongView)
    ViewOwnership.create(view, binding, epoch(4)).validate(fence) shouldBe Left(OwnershipError.Unowned)
    accepted(owned.release(fence)).validate(fence) shouldBe Left(OwnershipError.StaleEpoch)
  }

  it should "raise the epoch on release, so a released fence never validates again" in {
    val owned    = held(4)
    val fence    = accepted(owned.fence)
    owned.release(fence.copy(ownerId = owner(2))) shouldBe Left(OwnershipError.WrongOwner)
    val released = accepted(owned.release(fence))
    released.owner shouldBe None
    released.epoch shouldBe epoch(5)
    released.validate(fence) shouldBe Left(OwnershipError.StaleEpoch)
    released.release(fence) shouldBe Left(OwnershipError.StaleEpoch)
  }

  it should "release at the last epoch without raising it, and refuse a later acquisition" in {
    val owned    = held(Long.MaxValue)
    val released = accepted(owned.release(accepted(owned.fence)))
    released.owner shouldBe None
    released.epoch shouldBe last
    released.acquire(binding, last, owner(2)) shouldBe Left(OwnershipError.EpochExhausted)
  }

  "ViewOwnership.reconstitute" should "read back every record that the transitions reach" in {
    Seq(epoch(0), epoch(9), last).foreach { value =>
      ViewOwnership.reconstitute(view, binding, value, None) shouldBe Some(ViewOwnership.create(view, binding, value))
    }
    Seq(1L, 9L, Long.MaxValue).foreach { value =>
      ViewOwnership.reconstitute(view, binding, epoch(value), Some(owner(1))) shouldBe Some(held(value))
    }
  }

  it should "refuse a missing or malformed value" in {
    Seq(
      ViewOwnership.reconstitute(null.asInstanceOf[ViewKey], binding, epoch(1), None),
      ViewOwnership.reconstitute(view, null, epoch(1), None),
      ViewOwnership.reconstitute(view, binding, (-1L).asInstanceOf[ViewOwnershipEpoch], None),
      ViewOwnership.reconstitute(view, binding, epoch(1), null),
      ViewOwnership.reconstitute(view, binding, epoch(1), Some(ViewOwnerId.fromUuid(null))),
      // No acquisition gives an owner epoch 0.
      ViewOwnership.reconstitute(view, binding, epoch(0), Some(owner(1)))
    ).foreach(_ shouldBe None)
    // A text is no view key: the cast itself fails, before any record is read.
    a[ClassCastException] should be thrownBy "6:deviceview".asInstanceOf[ViewKey]
  }

  "The ViewOwnership constructor" should "refuse the same values from the mirror and the JVM" in {
    val mirror = summon[deriving.Mirror.ProductOf[ViewOwnership]]
    mirror.fromProduct((view, binding, epoch(1), None)) shouldBe ViewOwnership.create(view, binding, epoch(1))
    val constructor = classOf[ViewOwnership].getConstructors.head
    Seq[(ViewKey, Sha256Digest, Long, Option[UUID])](
      (null, binding, 1L, None),
      (view, null, 1L, None),
      (view, binding, -1L, None),
      (view, binding, 1L, null),
      (view, binding, 1L, Some(null)),
      (view, binding, 0L, Some(uuid(1)))
    ).foreach { (view, digest, value, held) =>
      intercept[IllegalArgumentException](mirror.fromProduct((view, digest, value, held)))
      intercept[InvocationTargetException](constructor.newInstance(view, digest, Long.box(value), held)).getCause shouldBe
        an[IllegalArgumentException]
    }
    // The mirror unboxes a missing epoch to 0: an owned record is refused,
    // an unowned one equals one at an explicit 0, so decode through reconstitute.
    intercept[IllegalArgumentException](mirror.fromProduct((view, binding, null, Some(owner(1)))))
    mirror.fromProduct((view, binding, null, None)) shouldBe ViewOwnership.create(view, binding, epoch(0))
    // A text is no view key, for the mirror and for Java code alike.
    a[ClassCastException] should be thrownBy mirror.fromProduct(("6,deviceview", binding, 1L, None))
    an[IllegalArgumentException] should be thrownBy constructor.newInstance("6,deviceview", binding, Long.box(1L), None)
  }
}
