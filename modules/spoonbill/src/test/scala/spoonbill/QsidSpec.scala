package spoonbill

import java.lang.reflect.InvocationTargetException
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.core.security.{DeviceId, SessionId}

class QsidSpec extends AnyFlatSpec with Matchers {
  private val invalid: Seq[(String, String)] = Seq(
    (null, "session"),
    ("device", null),
    ("", "session"),
    ("x/y", "session"),
    ("device", ".."),
    ("device", "."),
    ("x" * 129, "session"),
    ("device", "x" * 61),
    ("a,b", "session")
  )

  "Qsid.of" should "build a qualified session id from valid ids" in {
    val qsid = Qsid.of("device", "session")
    qsid shouldBe Qsid(DeviceId.fromString("device").get, SessionId.fromString("session").get)
    qsid.viewKey.value shouldBe "6,devicesession"
    qsid.toString shouldBe "device-session"
  }

  it should "throw IllegalArgumentException for an invalid id" in {
    invalid.foreach((device, session) => intercept[IllegalArgumentException](Qsid.of(device, session)))
  }

  private val device  = DeviceId.fromString("device").get
  private val session = SessionId.fromString("session").get

  "A Qsid" should "survive the Java serialization of a state, as development mode writes it" in {
    import spoonbill.state.javaSerialization.*
    val state = QsidSpec.State(Qsid.of("device", "session"), device)
    val data  = summon[spoonbill.state.StateSerializer[QsidSpec.State]].serialize(state)
    summon[spoonbill.state.StateDeserializer[QsidSpec.State]].deserialize(data) shouldBe Some(state)
  }

  "The Qsid constructor" should "refuse a missing id from the case class mirror" in {
    val mirror = summon[deriving.Mirror.ProductOf[Qsid]]
    mirror.fromProduct((device, session)) shouldBe Qsid.of("device", "session")
    Seq((null, session), (device, null)).foreach { pair =>
      intercept[IllegalArgumentException](mirror.fromProduct(pair))
    }
    // A text is no id: the mirror's cast fails before the constructor runs.
    a[ClassCastException] should be thrownBy mirror.fromProduct(("device", "session"))
  }

  it should "refuse a missing id from the JVM constructor" in {
    // Java code reaches this constructor with ids or missing values. Each id checked its rule
    // when it was built, so a missing one is what the constructor refuses.
    val constructor = classOf[Qsid].getConstructor(classOf[DeviceId], classOf[SessionId])
    constructor.newInstance(device, session) shouldBe Qsid.of("device", "session")
    Seq((null, session), (device, null)).foreach { (device, session) =>
      val error = intercept[InvocationTargetException](constructor.newInstance(device, session))
      error.getCause shouldBe an[IllegalArgumentException]
    }
    // A text is no id: the JVM refuses it before the constructor runs.
    an[IllegalArgumentException] should be thrownBy constructor.newInstance("device", "session")
  }
}

object QsidSpec {

  /** A state of an application that holds ids, outside the spec so that it holds nothing else. */
  final case class State(qsid: Qsid, device: DeviceId)
}
