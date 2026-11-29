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

  "A view fence" should "refuse a missing or malformed view, a missing owner and a negative epoch" in {
    // The id types erase on the JVM, where this constructor takes any values.
    val constructor = classOf[ViewFence].getConstructors.head
    constructor.newInstance("6,deviceview", uuid(1), Long.box(0L)) shouldBe ViewFence(view, owner(1), epoch(0))
    Seq[(String, UUID, Long)](
      (null, uuid(1), 0L),
      ("6:deviceview", uuid(1), 0L),
      ("6,deviceview", null, 0L),
      ("6,deviceview", uuid(1), -1L)
    ).foreach { (view, owner, epoch) =>
      intercept[InvocationTargetException](constructor.newInstance(view, owner, Long.box(epoch))).getCause shouldBe
        an[IllegalArgumentException]
    }
    val mirror = summon[deriving.Mirror.ProductOf[ViewFence]]
    intercept[IllegalArgumentException](mirror.fromProduct(("6:deviceview", uuid(1), 0L)))
  }

  "View ownership" should "start at the floor, unowned or held by a first owner" in {
    val unowned = ViewOwnership.create(view, binding, epoch(7))
    unowned.epoch shouldBe epoch(7)
    unowned.owner shouldBe None
    unowned.fence shouldBe Left(OwnershipError.Unowned)
    val held = ViewOwnership.create(view, binding, epoch(7), Some(owner(1)))
    held.fence shouldBe Right(ViewFence(view, owner(1), epoch(7)))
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
    val owned = ViewOwnership.create(view, binding, epoch(4), Some(owner(1)))
    val fence = accepted(owned.fence)
    owned.validate(fence) shouldBe Right(())
    owned.validate(fence.copy(ownerId = owner(2))) shouldBe Left(OwnershipError.WrongOwner)
    owned.validate(fence.copy(view = key("device", "other"))) shouldBe Left(OwnershipError.WrongView)
    owned.validate(fence.copy(epoch = epoch(5))) shouldBe Left(OwnershipError.StaleEpoch)
    owned.validate(null) shouldBe Left(OwnershipError.WrongView)
    ViewOwnership.create(view, binding, epoch(4)).validate(fence) shouldBe Left(OwnershipError.Unowned)
  }

  it should "raise the epoch on release, so a released fence never validates again" in {
    val owned    = ViewOwnership.create(view, binding, epoch(4), Some(owner(1)))
    val fence    = accepted(owned.fence)
    owned.release(fence.copy(ownerId = owner(2))) shouldBe Left(OwnershipError.WrongOwner)
    val released = accepted(owned.release(fence))
    released.owner shouldBe None
    released.epoch shouldBe epoch(5)
    released.validate(fence) shouldBe Left(OwnershipError.StaleEpoch)
    released.release(fence) shouldBe Left(OwnershipError.StaleEpoch)
  }

  it should "release at the last epoch without raising it, and refuse a later acquisition" in {
    val owned    = ViewOwnership.create(view, binding, last, Some(owner(1)))
    val released = accepted(owned.release(accepted(owned.fence)))
    released.owner shouldBe None
    released.epoch shouldBe last
    released.acquire(binding, last, owner(2)) shouldBe Left(OwnershipError.EpochExhausted)
  }

  "ViewOwnership.reconstitute" should "read back every combination of epoch and owner" in {
    Seq(epoch(0), epoch(9), last).foreach { value =>
      Seq(None, Some(owner(1))).foreach { held =>
        ViewOwnership.reconstitute(view, binding, value, held) shouldBe Some(ViewOwnership.create(view, binding, value, held))
      }
    }
  }

  it should "refuse a missing or malformed value" in {
    Seq(
      ViewOwnership.reconstitute(null.asInstanceOf[ViewKey], binding, epoch(1), None),
      ViewOwnership.reconstitute("6:deviceview".asInstanceOf[ViewKey], binding, epoch(1), None),
      ViewOwnership.reconstitute(view, null, epoch(1), None),
      ViewOwnership.reconstitute(view, binding, (-1L).asInstanceOf[ViewOwnershipEpoch], None),
      ViewOwnership.reconstitute(view, binding, epoch(1), null),
      ViewOwnership.reconstitute(view, binding, epoch(1), Some(ViewOwnerId.fromUuid(null)))
    ).foreach(_ shouldBe None)
  }

  "The ViewOwnership constructor" should "refuse the same values from the mirror and the JVM" in {
    val mirror = summon[deriving.Mirror.ProductOf[ViewOwnership]]
    mirror.fromProduct((view, binding, epoch(1), None)) shouldBe ViewOwnership.create(view, binding, epoch(1))
    val constructor = classOf[ViewOwnership].getConstructors.head
    Seq[(String, Sha256Digest, Long, Option[UUID])](
      (null, binding, 1L, None),
      ("6:deviceview", binding, 1L, None),
      ("6,deviceview", null, 1L, None),
      ("6,deviceview", binding, -1L, None),
      ("6,deviceview", binding, 1L, null),
      ("6,deviceview", binding, 1L, Some(null))
    ).foreach { (view, digest, value, held) =>
      intercept[IllegalArgumentException](mirror.fromProduct((view, digest, value, held)))
      intercept[InvocationTargetException](constructor.newInstance(view, digest, Long.box(value), held)).getCause shouldBe
        an[IllegalArgumentException]
    }
  }
}
