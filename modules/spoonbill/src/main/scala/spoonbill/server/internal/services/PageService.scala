package spoonbill.server.internal.services

import avocet.{Id, RenderContext, StatefulRenderContext, XmlNs}
import spoonbill.Context.Binding
import spoonbill.Qsid
import spoonbill.effect.Effect
import spoonbill.server.{ScriptNonce, SpoonbillServiceConfig}
import spoonbill.server.internal.NoticeRenderContext
import spoonbill.server.internal.services.PageService.UpgradeHeadRenderContextProxy
import spoonbill.state.ownership.StorageProtocol.PageRef

final class PageService[F[_]: Effect, S, M](config: SpoonbillServiceConfig[F, S, M], retryMillis: Long = 0L) {

  type B = Binding[F, S, M]

  private val mount = PageService.scriptString((config.rootPath / "").mkString, escapeHtml = true)
  private val clw = {
    val rc = new NoticeRenderContext[F, S, M](config.presetIds)
    config.connectionLostWidget(rc)
    PageService.scriptString(rc.forWidgetDecoder, escapeHtml = false)
  }

  def appendScripts(rc: RenderContext[_], qsid: Qsid, nonce: Option[ScriptNonce] = None): Unit =
    appendScripts(rc, qsid, nonce, None)

  private def appendScripts(
    rc: RenderContext[_],
    qsid: Qsid,
    nonce: Option[ScriptNonce],
    page: Option[PageRef]
  ): Unit = {
    val rp = config.rootPath
    val heartbeat: String = {
      val interval = config.heartbeatInterval.toMillis

      config.heartbeatLimit match {
        case Some(limit) =>
          s"{interval:$interval,limit:$limit}"
        case None =>
          s"{interval:$interval}"
      }
    }
    val presetIds         = if (config.presetIds) ",kid:true" else ""
    val wsFlag            = if (config.webSocketEnabled) "" else ",ws:false"
    val wsResume          = if (config.webSocketEnabled && config.sessionMode.accessControl.isEmpty) ",wsr:true" else ""
    val wsProtocolsFlag   = if (config.webSocketProtocolsEnabled) "" else ",wsp:false"
    val wsCompressionFlag = if (config.webSocketCompressionEnabled) ",wsc:true" else ""
    val authFlag          = if (config.sessionMode.accessControl.nonEmpty) ",auth:true" else ""
    val replacementFlag =
      if (config.sessionMode.completionConfig.exists(_.replacement.nonEmpty)) ",replacement:true" else ""
    // How long a long poll waits at most, in milliseconds. The client gives a
    // poll this long and a margin before it counts it as failed.
    val pollWait = s",lpw:${PollAdmissionMachine.pollWaitMillis(config.longPollingWait.toMillis, config.sessionIdleTimeout.toMillis)}"
    // Keep the generation as text even beyond JavaScript's safe integer range.
    val render = page.fold("")(ref => s",render:'${RenderReference.encode(qsid, ref)}'")
    val retry = if (page.nonEmpty && retryMillis > 0) s",guardRetry:$retryMillis" else ""
    val kfg =
      s"window['kfg']={sid:'${qsid.sessionId.value}',r:'$mount',clw:'$clw',heartbeat:$heartbeat" +
        s"$presetIds$wsFlag$wsResume$wsProtocolsFlag$wsCompressionFlag$authFlag$replacementFlag$pollWait$render$retry}"

    rc.openNode(XmlNs.html, "script")
    nonce.foreach(n => rc.setAttr(XmlNs.html, "nonce", n.value))
    rc.addTextNode(kfg)
    rc.closeNode("script")
    rc.openNode(XmlNs.html, "script")
    nonce.foreach(n => rc.setAttr(XmlNs.html, "nonce", n.value))
    rc.setAttr(XmlNs.html, name = "src", (rp / "static/spoonbill-client.min.js").mkString)
    rc.setAttr(XmlNs.html, name = "defer", "")
    rc.closeNode("script")
  }

  def setupStatefulProxy(
    rc: StatefulRenderContext[B],
    qsid: Qsid,
    k: (StatefulRenderContext[B], B) => Unit
  ): StatefulRenderContext[Binding[F, S, M]] = setupStatefulProxy(rc, qsid, k, None)

  private[services] def setupStatefulProxy(
    rc: StatefulRenderContext[B],
    qsid: Qsid,
    k: (StatefulRenderContext[B], B) => Unit,
    page: Option[PageRef]
  ): StatefulRenderContext[Binding[F, S, M]] =
    new StatefulRenderContext[B] with UpgradeHeadRenderContextProxy[B] { proxy =>
      val underlyingRenderContext: RenderContext[B] = rc
      def upgradeHead(): Unit                       = appendScripts(rc, qsid, None, page)
      def subsequentId: Id                          = rc.subsequentId
      def currentId: Id                             = rc.currentId
      def currentContainerId: Id                    = rc.currentContainerId
      override def addMisc(misc: B): Unit           = k(proxy, misc)
    }

  def setupStatelessProxy(
    rc: RenderContext[B],
    qsid: Qsid,
    nonce: Option[ScriptNonce] = None
  ): RenderContext[Binding[F, S, M]] = setupStatelessProxy(rc, qsid, nonce, None)

  private[services] def setupStatelessProxy(
    rc: RenderContext[B],
    qsid: Qsid,
    nonce: Option[ScriptNonce],
    page: Option[PageRef]
  ): RenderContext[Binding[F, S, M]] =
    new UpgradeHeadRenderContextProxy[B] { proxy =>
      val underlyingRenderContext: RenderContext[B] = rc
      def upgradeHead(): Unit                       = appendScripts(rc, qsid, nonce, page)
    }
}

object PageService {

  // Both values are single-quoted JavaScript strings. Only the notice has a
  // client-side HTML decoder. For the mount, hide the four characters that
  // the outer text renderer would otherwise turn into entity references.
  private def scriptString(value: String, escapeHtml: Boolean): String = {
    val out = new StringBuilder(value.length)
    value.foreach {
      case '\\'              => out.append("\\\\")
      case '\''              => out.append("\\'")
      case '\n'              => out.append("\\n")
      case '\r'              => out.append("\\r")
      case '\u2028'          => out.append("\\u2028")
      case '\u2029'          => out.append("\\u2029")
      case '<' if escapeHtml => out.append("\\x3c")
      case '>' if escapeHtml => out.append("\\x3e")
      case '&' if escapeHtml => out.append("\\x26")
      case '"' if escapeHtml => out.append("\\x22")
      case c                 => out.append(c)
    }
    out.result()
  }

  trait RenderContextProxy[-M] extends RenderContext[M] {
    def underlyingRenderContext: RenderContext[M]
    def openNode(xmlns: XmlNs, name: String): Unit               = underlyingRenderContext.openNode(xmlns, name)
    def closeNode(name: String): Unit                            = underlyingRenderContext.closeNode(name)
    def setAttr(xmlNs: XmlNs, name: String, value: String): Unit = underlyingRenderContext.setAttr(xmlNs, name, value)
    def setStyle(name: String, value: String): Unit              = underlyingRenderContext.setStyle(name, value)
    def addTextNode(text: String): Unit                          = underlyingRenderContext.addTextNode(text)
    def addMisc(misc: M): Unit                                   = underlyingRenderContext.addMisc(misc)
  }

  trait UpgradeHeadRenderContextProxy[-M] extends RenderContextProxy[M] {

    private var headWasOpened = false

    protected def upgradeHead(): Unit

    override def openNode(xmlNs: XmlNs, name: String): Unit =
      if (!headWasOpened && name == "body" && xmlNs == XmlNs.html) {
        // Head wasn't opened above. It means
        // programmer didn't include head() in the page.
        underlyingRenderContext.openNode(XmlNs.html, "head")
        upgradeHead()
        underlyingRenderContext.closeNode("head")
        underlyingRenderContext.openNode(xmlNs, name)
      } else if (xmlNs == XmlNs.html && name == "head") {
        headWasOpened = true
        underlyingRenderContext.openNode(xmlNs, name)
        upgradeHead()
      } else {
        underlyingRenderContext.openNode(xmlNs, name)
      }

    override def closeNode(name: String): Unit =
      underlyingRenderContext.closeNode(name)
  }
}
