package spoonbill.server.internal.services

import avocet.XmlNs
import avocet.dsl.*
import avocet.dsl.html.*
import avocet.impl.DiffRenderContext
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.Future
import spoonbill.Qsid
import spoonbill.effect.Effect
import spoonbill.internal.RemoteDomChangesPerformer
import spoonbill.server.{ScriptNonce, SpoonbillServiceConfig, StateLoader}
import spoonbill.server.internal.Html5RenderContext
import spoonbill.testExecution.defaultExecutor

final class PageScriptNonceSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future] = Effect.futureEffect
  private val qsid = Qsid.of("device", "session")

  "The page proxy" should "put both framework scripts first in an explicit or synthesized head" in {
    for {
      preset <- List(false, true)
      explicit <- List(false, true)
    } withClue(s"preset=$preset explicit=$explicit") {
      val config = SpoonbillServiceConfig[Future, Unit, Unit](
        stateLoader = StateLoader.default(()),
        presetIds = preset,
        document = _ => if (explicit) Html(head(title("page")), body(div("page"))) else Html(body(div("page")))
      )
      val rc    = new Html5RenderContext[Future, Unit, Unit](preset)
      val nonce = ScriptNonce.random()
      config.document(())(new PageService(config).setupStatelessProxy(rc, qsid, Some(nonce)))

      def id(n: Int): String = if (preset) s""" k="$n"""" else ""
      val html = rc.mkString
      html should startWith(s"""<html${id(1)}><head${id(1)}><script${id(1)} nonce="${nonce.value}">window['kfg']""")
      val bundle =
        s"""<script${id(2)} nonce="${nonce.value}" src="/static/spoonbill-client.min.js" defer=""></script>"""
      val next = if (explicit) "<title" else "</head>"
      html should include("</script>" + bundle + next)
      "nonce=".r.findAllIn(html).length shouldBe 2
    }
  }

  it should "keep the page nonce out of a live view reset for the same session" in {
    val config = SpoonbillServiceConfig[Future, Unit, Unit](
      stateLoader = StateLoader.default(()),
      document = _ => Html(body(div("page"))),
      contentSecurityPolicy = Some(_ => fail("A render must not build the page policy"))
    )
    val service = new PageService(config)
    val nonce   = ScriptNonce.random()
    val page    = new Html5RenderContext[Future, Unit, Unit](presetId = false)
    config.document(())(service.setupStatelessProxy(page, qsid, Some(nonce)))
    page.mkString should include(nonce.value)

    // As on a guarded attach, generate the reset frame from an empty HTML root.
    val live = DiffRenderContext[service.B]()
    live.openNode(XmlNs.html, "html")
    live.closeNode("html")
    live.finalizeDocument()
    live.swap()
    live.reset()
    config.document(())(service.setupStatefulProxy(live, qsid, (_, _) => ()))
    live.finalizeDocument()
    val changes = new RemoteDomChangesPerformer
    live.diff(changes)
    val frame = changes.buffer.toString
    frame should include("kfg")
    frame should include("spoonbill-client.min.js")
    frame should not include "nonce"
    frame should not include nonce.value
  }
}
