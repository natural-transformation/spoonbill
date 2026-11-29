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

  "The Qsid constructor" should "refuse invalid ids from the case class mirror" in {
    val mirror = summon[deriving.Mirror.ProductOf[Qsid]]
    mirror.fromProduct(("device", "session")) shouldBe Qsid.of("device", "session")
    invalid.foreach { pair =>
      intercept[IllegalArgumentException](mirror.fromProduct(pair))
    }
  }

  it should "refuse invalid ids from the JVM constructor" in {
    // The id types erase to String, so Java code reaches this constructor with any strings.
    val constructor = classOf[Qsid].getConstructor(classOf[String], classOf[String])
    constructor.newInstance("device", "session") shouldBe Qsid.of("device", "session")
    invalid.foreach { (device, session) =>
      val error = intercept[InvocationTargetException](constructor.newInstance(device, session))
      error.getCause shouldBe an[IllegalArgumentException]
    }
  }
}
