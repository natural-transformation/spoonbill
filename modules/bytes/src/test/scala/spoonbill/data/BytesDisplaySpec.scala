package spoonbill.data

import org.scalatest.funsuite.AnyFunSuite

final class BytesDisplaySpec extends AnyFunSuite {
  test("empty bytes have an empty hex string and a printable representation") {
    assert(Bytes.empty.asHexString == "")
    assert(Bytes.empty.toString == "Bytes()")
    assert(Bytes.wrap(Array.emptyByteArray).toString == "Bytes()")
  }

  test("nonempty bytes keep two lowercase digits and one space between bytes") {
    assert(Bytes.wrap(Array[Byte](0, 15, 16, -128, -1)).asHexString == "00 0f 10 80 ff")
    assert(Bytes.wrap(Array[Byte](5)).toString == "Bytes(05)")
  }
}
