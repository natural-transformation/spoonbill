import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.state.{StateDeserializer, StateSerializer}
import spoonbill.state.javaSerialization.*
import spoonbill.web.FormData

class FormDataExampleSpec extends AnyFlatSpec with Matchers {
  "A submitted form" should "preserve ordered text and repeated names across Java serialization" in {
    val fields = Vector("text" -> "café", "" -> "unnamed", "multiLineText" -> "雪\n🌷", "text" -> "last")
    val form = FormData(fields.map { case (name, value) =>
      FormData.Entry(name, ByteBuffer.wrap(value.getBytes(UTF_8)), Nil)
    })
    val submitted = State.fromFormData(form)
    form.content.head.value.put(0, 'X'.toByte)
    submitted.fields shouldBe Some(fields)
    val bytes = summon[StateSerializer[State]].serialize(submitted)
    val restored = summon[StateDeserializer[State]].deserialize(bytes)
    restored.flatMap(_.fields) shouldBe Some(fields)
  }
}
