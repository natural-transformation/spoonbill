package spoonbill.state

import java.io.{ByteArrayInputStream, InvalidClassException, InvalidObjectException, ObjectInputStream}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.core.security.DeviceId
import spoonbill.core.sensitive.{Purpose, RegionId}
import spoonbill.state.javaSerialization.*

class JavaSerializationSpec extends AnyFlatSpec with Matchers {
  import JavaSerializationSpec.*

  private def written[T](state: T): Array[Byte]     = summon[StateSerializer[T]].serialize(state)
  private def read[T](data: Array[Byte]): Option[T] = summon[StateDeserializer[T]].deserialize(data)

  /** What a plain stream does with the same bytes: the exception behind the codec's answer. */
  private def raw(data: Array[Byte]): AnyRef = {
    val in = new ObjectInputStream(new ByteArrayInputStream(data))
    try in.readObject()
    finally in.close()
  }

  /** The stream with one text in it replaced by another of the same length. */
  private def replaced(data: Array[Byte], from: String, to: String): Array[Byte] = {
    to.length shouldBe from.length
    val text = new String(data, "ISO-8859-1")
    // The text is in the stream exactly once.
    text.indexOf(from) should be >= 0
    text.indexOf(from) shouldBe text.lastIndexOf(from)
    text.replace(from, to).getBytes("ISO-8859-1")
  }

  private val names = Names(RegionId.parse("mfa-output").toOption.get, Purpose.parse("recovery").toOption.get)

  "Java serialization" should "write and read back a state that holds a region id and a purpose" in {
    read[Names](written(names)) shouldBe Some(names)
  }

  it should "answer no state for a stream of a class whose serial version changed" in {
    // The stream of a `TextB`, serial version 8, read as a `TextA`, whose serial version is 7.
    val data = replaced(written(TextB("device")), "TextB", "TextA")
    an[InvalidClassException] should be thrownBy raw(data)
    read[TextA](data) shouldBe None
  }

  it should "answer no state for a field of another type in a class with a fixed serial version" in {
    // `TextA` and `IdedA` have one serial version and one field name. The stream of a `TextA` holds a
    // `String` where an `IdedA` holds a `DeviceId`, as a state that 13.x wrote holds the text of an id.
    val data = replaced(written(TextA("device")), "TextA", "IdedA")
    a[ClassCastException] should be thrownBy raw(data)
    read[IdedA](data) shouldBe None
  }

  it should "pass on a stream that a class refuses when it is read back" in {
    // A region id with capital letters breaks the rule of `parse`: `readResolve` refuses it, and the
    // codec does not take that for a state of another type.
    an[InvalidObjectException] should be thrownBy read[Names](replaced(written(names), "mfa-output", "MFA-OUTPUT"))
  }
}

object JavaSerializationSpec {

  /** States of an application, outside the spec so that each holds nothing else. */
  final case class Names(region: RegionId, purpose: Purpose)
  @SerialVersionUID(7L) final case class TextA(value: String)
  @SerialVersionUID(8L) final case class TextB(value: String)
  @SerialVersionUID(7L) final case class IdedA(value: DeviceId)
}
