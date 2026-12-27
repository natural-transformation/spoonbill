package spoonbill.internal

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

final class JsonEscapeSpec extends AnyFlatSpec with Matchers {
  private def escaped(text: String, unicode: Boolean): String = {
    val out = new StringBuilder
    jsonEscape(out, text, unicode)
    out.result()
  }

  "jsonEscape" should "preserve short escapes and printable ASCII in both modes" in {
    for (unicode <- List(false, true)) {
      escaped(" \"\\\b\f\n\r\t/~", unicode) shouldBe " \\\"\\\\\\b\\f\\n\\r\\t/~"
      escaped("\u0000\u001f", unicode) shouldBe "\\u0000\\u001f"
    }
  }

  it should "keep the wire spelling of every code unit above printable ASCII" in {
    val input = (127 to Char.MaxValue.toInt).map(_.toChar).mkString
    escaped(input, unicode = false) shouldBe input
    escaped(input, unicode = true) shouldBe input.iterator.map(c => "\\u%04x" format c.toInt).mkString
    escaped("😀", unicode = true) shouldBe "\\ud83d\\ude00"
  }
}
