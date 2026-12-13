package spoonbill.server.internal.services

import scala.annotation.tailrec
import spoonbill.Qsid
import spoonbill.state.ownership.StorageProtocol.{PageRef, StoreId}
import spoonbill.web.{Path, PathAndQuery}

/** The server's render identity is separate from the browser's page and replay cursor. */
private[spoonbill] enum RenderReference {
  case Unbound
  case Invalid
  case Bound(page: PageRef)
}

private[spoonbill] object RenderReference {
  val Parameter = "__spoonbill_render"

  /** The device cookie and session path already supply the key. Neither id belongs here. */
  def encode(qsid: Qsid, page: PageRef): String = {
    require(page.key == qsid.viewKey, "The render belongs to another view")
    s"${page.store.value}.${page.generation}"
  }

  private def decode(qsid: Qsid, value: String): RenderReference = {
    // A canonical UUID, a dot and a positive Long. Avoid parsing arbitrary-length input.
    if (value == null || value.length < 38 || value.length > 56 || value.charAt(36) != '.') Invalid
    else {
      val generation = value.substring(37)
      val page = for {
        store <- PollAdmissionMachine.page(value.substring(0, 36))
        number <- generation.toLongOption if number > 0 && number.toString == generation
      } yield PageRef(StoreId(store), qsid.viewKey, number)
      page.fold[RenderReference](Invalid)(Bound(_))
    }
  }

  /** A duplicate, even of the same value, cannot select a page by query order. */
  def read(qsid: Qsid, address: PathAndQuery): RenderReference = {
    import PathAndQuery.{:&, :?}

    def add(prior: RenderReference, field: (String, String)): RenderReference =
      if (field._1 != Parameter) prior
      else if (prior == Unbound) decode(qsid, field._2)
      else Invalid

    @tailrec def loop(rest: PathAndQuery, found: RenderReference): RenderReference = rest match {
      case :&(prev, field) => loop(prev, add(found, field))
      case :?(_, field)    => add(found, field)
      case _: Path         => found
    }
    loop(address, Unbound)
  }
}
