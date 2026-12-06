package spoonbill.core.auth

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.core.auth.BrowserCapacityResource.*

class BrowserPersistenceUsageSpec extends AnyFlatSpec with Matchers {
  "Browser capacity warnings" should "separate retained and active limits at exact thresholds" in {
    val limits = BrowserPersistenceLimits(
      retainedBindings = 5,
      retainedViews = 10,
      retainedCeremonies = 10,
      deliveryMaterials = 10,
      activeViewsPerBinding = 5,
      ceremoniesPerBinding = 5
    )
    val usage = BrowserPersistenceUsage(4, 7, 1, 10, 0, 1, 4, limits)
    usage.warnings().map(_.resource) shouldBe
      Vector(RetainedBindings, RetainedCeremonies, CeremoniesPerBinding)
    usage.warnings().filter(_.exhausted).map(_.resource) shouldBe Vector(RetainedCeremonies)
    usage.warnings(100).map(_.resource) shouldBe Vector(RetainedCeremonies)
    usage.copy(activeViews = 0, maxActiveViewsPerBinding = 0).warnings() shouldBe usage.warnings()
    intercept[IllegalArgumentException](usage.warnings(0))
    intercept[IllegalArgumentException](usage.warnings(101))
  }

  it should "round small limits upward and handle large limits without overflow" in {
    val limits = BrowserPersistenceLimits(retainedBindings = Int.MaxValue, retainedViews = 3)
    val usage  = BrowserPersistenceUsage(Int.MaxValue.toLong, 2, 0, 0, 0, 0, 0, limits)
    usage.warnings().map(_.resource) shouldBe Vector(RetainedBindings)
    usage.copy(retainedViews = 3).warnings().map(_.resource) should contain(RetainedViews)
  }

  "Browser persistence usage" should "refuse missing limits, whose warnings it could not compute" in {
    // Without the check the record is built, and its first call of `warnings`
    // throws `NullPointerException`.
    intercept[IllegalArgumentException](BrowserPersistenceUsage(0L, 0L, 0L, 0L, 0L, 0L, 0L, null))
  }

  it should "refuse a negative count, in each of its eight places" in {
    val limits = BrowserPersistenceLimits()
    for (place <- 0 until 8) {
      val counts = Vector.tabulate(8)(at => if (at == place) -1L else 0L)
      intercept[IllegalArgumentException](
        BrowserPersistenceUsage(counts(0), counts(1), counts(2), counts(3), counts(4), counts(5), counts(6), limits, counts(7))
      )
    }
    BrowserPersistenceUsage(0L, 0L, 0L, 0L, 0L, 0L, 0L, limits, 0L).warnings() shouldBe Vector.empty
  }

  "A capacity warning" should "refuse a missing resource, a negative use and a limit that is not above zero" in {
    intercept[IllegalArgumentException](BrowserCapacityWarning(null, 0L, 1L))
    intercept[IllegalArgumentException](BrowserCapacityWarning(RetainedBindings, -1L, 1L))
    intercept[IllegalArgumentException](BrowserCapacityWarning(RetainedBindings, 0L, 0L))
    intercept[IllegalArgumentException](BrowserCapacityWarning.fromProduct((RetainedBindings, 0L, -1L)))
    BrowserCapacityWarning(RetainedBindings, 0L, 1L).exhausted shouldBe false
  }

  "A capacity resource" should "print the name of its count, as log lines and metric names use it" in {
    BrowserCapacityResource.values.toVector.map(_.toString) shouldBe Vector(
      "retainedBindings",
      "anonymousBindings",
      "retainedViews",
      "retainedCeremonies",
      "deliveryMaterials",
      "activeViewsPerBinding",
      "ceremoniesPerBinding"
    )
    // Scala's own reading of a resource takes the case name, not the printed one.
    BrowserCapacityResource.valueOf("RetainedBindings") shouldBe RetainedBindings
    intercept[IllegalArgumentException](BrowserCapacityResource.valueOf("retainedBindings"))
  }
}
