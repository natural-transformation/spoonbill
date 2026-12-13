/*
 * Copyright 2017-2020 Aleksey Fomkin
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package spoonbill.server.internal.services

import spoonbill.Qsid
import spoonbill.effect.Effect
import spoonbill.effect.syntax._
import spoonbill.server.{HttpRequest, HttpResponse, ScriptNonce, SpoonbillServiceConfig}
import spoonbill.server.internal.{Cookies, Html5RenderContext}
import spoonbill.state.ownership.StorageProtocol.PageRef
import spoonbill.web.{Headers, PathAndQuery}
import spoonbill.web.Response.Status

private[spoonbill] final class ServerSideRenderingService[F[_]: Effect, S, M](
  sessionsService: SessionsService[F, S, _],
  pageService: PageService[F, S, M],
  config: SpoonbillServiceConfig[F, S, M]
) {

  def canBeRendered(pq: PathAndQuery): Boolean =
    config.router.toState.isDefinedAt(pq)

  def serverSideRenderedPage(request: HttpRequest[F], nonce: Option[ScriptNonce] = None): F[HttpResponse[F]] =
    sessionsService.initSession(request).flatMap { qsid =>
      sessionsService.renderPage(qsid, request)((state, page) => renderResponse(qsid, request, state, nonce, page))
    }

  private def renderResponse(
    qsid: Qsid,
    request: HttpRequest[F],
    state: S,
    nonce: Option[ScriptNonce],
    page: Option[PageRef]
  ): F[HttpResponse[F]] =
    for {
      // Check access before constructing or rendering the document.
      _ <- config.sessionMode.accessControl.fold(Effect[F].unit)(_.authorizeHttp(request, state))
      rc     = new Html5RenderContext[F, S, M](config.presetIds)
      proxy  = pageService.setupStatelessProxy(rc, qsid, nonce, page)
      _      = rc.builder.append("<!DOCTYPE html>\n")
      _      = config.document(state)(proxy)
      rendered = rc.mkString
      // Preserve the earlier check and revalidate before releasing rendered output.
      _ <- config.sessionMode.accessControl.fold(Effect[F].unit)(_.authorizeHttp(request, state))
      response <- HttpResponse(
                    Status.Ok,
                    rendered,
                    Seq(
                      Headers.ContentTypeHtmlUtf8,
                      if (config.sessionMode.accessControl.nonEmpty) "Cache-Control" -> "no-store" else Headers.CacheControlNoCache,
                      Headers.setCookie(
                        Cookies.DeviceId,
                        qsid.deviceId.value,
                        config.rootPath.mkString,
                        maxAge = 60 * 60 * 24 * 365 * 10 /* 10 years */
                      )
                    )
                  )
    } yield response
}
