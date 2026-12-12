package spoonbill.server.internal.services

import spoonbill.Qsid
import spoonbill.effect.Effect
import spoonbill.server.{SpoonbillServiceConfig, StateLoader}
import spoonbill.server.internal.Html5RenderContext
import spoonbill.testExecution.defaultExecutor
import spoonbill.web.PathAndQuery
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.Future

class PageServiceSpec extends AnyFlatSpec with Matchers {

  private def mkConfig(protocolsEnabled: Boolean, compressionEnabled: Boolean = false) =
    SpoonbillServiceConfig[Future, Unit, Unit](
      stateLoader = StateLoader.default(()),
      webSocketProtocolsEnabled = protocolsEnabled,
      webSocketCompressionEnabled = compressionEnabled
    )

  "appendScripts" should "preserve the default bootstrap bytes" in {
    implicit val effect: Effect[Future] = Effect.futureEffect
    val config = SpoonbillServiceConfig[Future, Unit, Unit](stateLoader = StateLoader.default(()))
    val rc = new Html5RenderContext[Future, Unit, Unit](presetId = false)
    new PageService(config).appendScripts(rc, Qsid.of("device", "session"))
    rc.mkString shouldBe
      "<script>window['kfg']={sid:'session',r:'/',clw:'&lt;div style=&quot;position:fixed;top:0;left:0;right:0;" +
        "background-color:lightyellow;border-bottom:1px solid black;padding:10px;&quot;&gt;Connection lost. " +
        "Waiting to resume.&lt;/div&gt;',heartbeat:{interval:5000,limit:2},wsr:true,lpw:15000}</script>" +
        """<script src="/static/spoonbill-client.min.js" defer=""></script>"""
  }

  it should "keep the mount in one JavaScript string and escape the bundle URL as an HTML attribute" in {
    implicit val effect: Effect[Future] = Effect.futureEffect
    val config = mkConfig(protocolsEnabled = true).copy(rootPath = PathAndQuery.Root / "'\\\n\r\u2028\u2029<>&\"")
    val rc = new Html5RenderContext[Future, Unit, Unit](presetId = false)
    new PageService(config).appendScripts(rc, Qsid.of("device", "session"))

    rc.mkString should include("r:'/\\'\\\\\\n\\r\\u2028\\u2029\\x3c\\x3e\\x26\\x22/'")
    rc.mkString should include("src=\"/'\\\n\r\u2028\u2029&lt;&gt;&amp;&quot;/static/spoonbill-client.min.js\"")
  }

  it should "include wsp flag when protocols are disabled" in {
    implicit val effect: Effect[Future] = Effect.futureEffect
    val service = new PageService[Future, Unit, Unit](mkConfig(protocolsEnabled = false))
    val rc = new Html5RenderContext[Future, Unit, Unit](presetId = false)

    service.appendScripts(rc, Qsid.of("device", "session"))

    rc.mkString should include("wsp:false")
  }

  it should "omit wsp flag when protocols are enabled" in {
    implicit val effect: Effect[Future] = Effect.futureEffect
    val service = new PageService[Future, Unit, Unit](mkConfig(protocolsEnabled = true))
    val rc = new Html5RenderContext[Future, Unit, Unit](presetId = false)

    service.appendScripts(rc, Qsid.of("device", "session"))

    rc.mkString should not include "wsp:false"
  }

  it should "omit WebSocket compression unless it is explicitly enabled" in {
    implicit val effect: Effect[Future] = Effect.futureEffect
    val defaultService = new PageService[Future, Unit, Unit](mkConfig(protocolsEnabled = true))
    val defaultRc = new Html5RenderContext[Future, Unit, Unit](presetId = false)
    defaultService.appendScripts(defaultRc, Qsid.of("device", "session"))
    defaultRc.mkString should not include "wsc:true"

    val enabledService = new PageService[Future, Unit, Unit](mkConfig(protocolsEnabled = true, compressionEnabled = true))
    val enabledRc = new Html5RenderContext[Future, Unit, Unit](presetId = false)
    enabledService.appendScripts(enabledRc, Qsid.of("device", "session"))
    enabledRc.mkString should include("wsc:true")
  }
}
