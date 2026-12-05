package spoonbill.core.formal

import Codec.*
import spoonbill.core.security.Sha256Digest

/**
 * `Sha256Digest` against `Sha256Digest.lean`: its length, its copies and its
 * equality.
 */
private[formal] object Sha256DigestModel {

  /** The bytes `seed`, `seed + 1`, and so on, as the model builds them. */
  private def bytes(seed: Int, size: Int): Array[Byte] = Array.tabulate(size)(index => ((seed + index) % 256).toByte)

  private def hex(value: Array[Byte]): String = value.map(byte => f"${byte & 0xff}%02x").mkString

  private def digest(source: Array[Byte]): Sha256Digest =
    Sha256Digest.fromBytes(source).fold(error => sys.error(s"Not a digest: $error"), identity)

  // Scala's `private` does not reach the JVM: this is how Java code calls the constructor.
  private val constructor = classOf[Sha256Digest].getDeclaredConstructor(classOf[Array[Byte]])

  /** Whether two digests are equal. Equal digests must have one hash code. */
  private def same(first: Sha256Digest, second: Sha256Digest): String =
    if (first == second && first.hashCode != second.hashCode) "equal digests with different hash codes"
    else (first == second).toString

  val table: ModelTable = ModelTable(
    "sha256-digest",
    Map(
      "fromBytes" -> { row =>
        val source = if (row(0) == "null") null else bytes(1, row(0).toInt)
        showEither(Sha256Digest.fromBytes(source))(built => hex(built.bytes))
      },
      // The constructor refuses what `fromBytes` refuses.
      "construct" -> { row =>
        val source = if (row(0) == "null") null else bytes(1, row(0).toInt)
        built(constructor.newInstance(source))(made => hex(made.bytes))
      },
      // A missing text is refused; a present one gives a digest of 32 bytes.
      "ofUtf8" -> { row =>
        val source = nullable(row(0))(text)
        built(Sha256Digest.ofUtf8(source))(made => made.bytes.length.toString)
      },
      // The caller writes into the array it built the digest from.
      "writeSource" -> { row =>
        val source = bytes(1, 32)
        val built  = digest(source)
        source(row(0).toInt) = row(1).toInt.toByte
        s"${hex(built.bytes)}/${hex(source)}"
      },
      // The same for a digest that the constructor built, as Java code can call it.
      "constructWriteSource" -> { row =>
        val source = bytes(1, 32)
        val built  = constructor.newInstance(source)
        source(row(0).toInt) = row(1).toInt.toByte
        s"${hex(built.bytes)}/${hex(source)}"
      },
      // The caller writes into the array that `bytes` returned, then asks again.
      "writeCopy" -> { row =>
        val built = digest(bytes(1, 32))
        val copy  = built.bytes
        copy(row(0).toInt) = row(1).toInt.toByte
        s"${hex(built.bytes)}/${hex(copy)}"
      },
      "toString" -> (row => digest(bytes(row(0).toInt, 32)).toString),
      "equals"   -> (row => same(digest(bytes(row(0).toInt, 32)), digest(bytes(row(1).toInt, 32)))),
      // A digest and something that is no digest: a missing reference, its own text, its own bytes.
      "equalsOther" -> { row =>
        val built = digest(bytes(1, 32))
        val other: Any = row(0) match {
          case "null"  => null
          case "text"  => built.toString
          case "bytes" => built.bytes
        }
        built.equals(other).toString
      },
      // Two digests that differ in one byte only, at the place of the row.
      "differsAt" -> { row =>
        val changed = bytes(1, 32)
        changed(row(0).toInt) = (changed(row(0).toInt) + 1).toByte
        same(digest(bytes(1, 32)), digest(changed))
      }
    )
  )
}
