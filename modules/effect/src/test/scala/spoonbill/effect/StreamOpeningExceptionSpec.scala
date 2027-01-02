package spoonbill.effect

import org.scalatest.funsuite.AnyFunSuite

final class StreamOpeningExceptionSpec extends AnyFunSuite {
  test("an absent cause leaves the opening diagnostic intact") {
    val failure = new StreamOpeningException(null)
    assert(failure.getMessage == "Cannot open the source of this stream")
    assert(failure.getCause == null)
  }

  test("a cause that cannot be printed still has an identifiable diagnostic") {
    val cause = new RuntimeException {
      override def toString: String = throw new IllegalStateException("cannot render")
    }
    val failure = new StreamOpeningException(cause)
    assert(failure.getMessage.endsWith(cause.getClass.getName))
    assert(failure.getCause eq cause)
  }
}
