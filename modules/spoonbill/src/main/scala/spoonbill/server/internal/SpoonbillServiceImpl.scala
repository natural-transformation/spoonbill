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

package spoonbill.server.internal

import spoonbill.Qsid
import spoonbill.core.security.SessionId
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Stream}
import spoonbill.effect.syntax.*
import spoonbill.server._
import spoonbill.server.internal.services._
import spoonbill.web.PathAndQuery._
import spoonbill.web.Response
import scala.util.control.NonFatal

private[spoonbill] final class SpoonbillServiceImpl[F[_]: Effect](
  http: PartialFunction[HttpRequest[F], F[HttpResponse[F]]],
  commonService: CommonService[F],
  filesService: FilesService[F],
  messagingService: MessagingService[F],
  postService: PostService[F],
  ssrService: ServerSideRenderingService[F, _, _],
  authenticationService: Option[AuthenticationCompletionService[F]] = None,
  guardedSessions: Boolean = false,
  contentSecurityPolicy: Option[ScriptNonce => ContentSecurityPolicy] = None
) extends SpoonbillService[F] {

  def http(request: HttpRequest[F]): F[HttpResponse[F]] =
    (Cookies.deviceId(request), request.pq) match {

      case (_, Root / "auth" / "complete") if authenticationService.nonEmpty =>
        authenticationService.fold(commonService.notFoundResponseF)(_.complete(request))
      case (_, Root / "auth" / "logout") if authenticationService.nonEmpty =>
        authenticationService.fold(commonService.notFoundResponseF)(_.logout(request))
      case (_, Root / "auth" / "recover") if authenticationService.nonEmpty =>
        authenticationService.fold(commonService.notFoundResponseF)(_.recoverReplacement(request))
      case (_, Root / "auth" / "replacement-bootstrap.js") if authenticationService.nonEmpty =>
        authenticationService.fold(commonService.notFoundResponseF)(_.replacementBootstrapScript(request))

      // Legacy attachment and long-polling routes have no per-request session
      // binding. Fail closed until those transports participate in the guard.
      case (_, path) if guardedSessions && path.startsWith("bridge") =>
        request.body.cancel().flatMap(_ => commonService.notFoundResponseF)

      // Static files
      case (_, Root / "static") =>
        commonService.notFoundResponseF
      case (_, path) if path.startsWith("static") =>
        filesService.resourceFromClasspath(path)

      // Long polling
      case (Some(deviceId), Root / "bridge" / "long-polling" / Session(sessionId) / "publish") =>
        messagingService.longPollingPublish(Qsid(deviceId, sessionId), request, request.body)
      case (Some(deviceId), Root / "bridge" / "long-polling" / Session(sessionId) / "subscribe") =>
        messagingService.longPollingSubscribe(Qsid(deviceId, sessionId), request)

      // Data for app given via POST requests
      case (Some(deviceId), Root / "bridge" / Session(sessionId) / "form-data" / descriptor) =>
        transfer(request, Qsid(deviceId, sessionId))(postService.formData(_, descriptor, request.headers, request.body))
      case (Some(deviceId), Root / "bridge" / Session(sessionId) / "file" / descriptor / "info") =>
        transfer(request, Qsid(deviceId, sessionId))(postService.filesInfo(_, descriptor, request.body))
      case (Some(deviceId), Root / "bridge" / Session(sessionId) / "file" / descriptor / _) =>
        transfer(request, Qsid(deviceId, sessionId))(postService.downloadFile(_, descriptor))
      case (Some(deviceId), Root / "bridge" / Session(sessionId) / "file" / descriptor) =>
        transfer(request, Qsid(deviceId, sessionId)) { id =>
          postService.uploadFile(id, descriptor, request.headers, request.body)
        }

      // Server side rendering
      case (_, path) if path == Root || ssrService.canBeRendered(request.pq) =>
        for {
          // Build before preparing any cookies or session state. Both HTML
          // branches use this response's nonce and the same callback result.
          policy <- Effect[F].delay {
                      contentSecurityPolicy.map { build =>
                        val nonce = ScriptNonce.random()
                        nonce -> build(nonce).headers
                      }
                    }
          nonce = policy.map(_._1)
          initial <- authenticationService
                       .fold(Effect[F].pure(request -> Seq.empty[(String, String)]))(_.prepareInitial(request))
          bootstrap <- authenticationService.fold(Effect[F].pure(Option.empty[HttpResponse[F]]))(
                         _.replacementBootstrap(initial._1, nonce)
                       )
          response <- bootstrap.fold(ssrService.serverSideRenderedPage(initial._1, nonce))(Effect[F].pure)
        } yield response.copy(headers = response.headers ++ initial._2 ++ policy.fold(Seq.empty[(String, String)])(_._2))

      // Not found
      case _ => http.applyOrElse(request, (_: HttpRequest[F]) => commonService.notFoundResponseF)
    }

  // These routes bypass the transport tables. Never hand a generation-bound
  // request to a service that can only find the application by session key.
  private def transfer(request: HttpRequest[F], qsid: Qsid)(handle: Qsid => F[HttpResponse[F]]): F[HttpResponse[F]] =
    if (RenderReference.read(qsid, request.pq) == RenderReference.Unbound) handle(qsid)
    else Effect[F].delayAsync(request.body.cancel()).recover { case NonFatal(_) => () }
      .map(_ => Response(Response.Status.Gone, Stream.empty[F, Bytes], Nil, contentLength = Some(0L)))

  def ws(wsRequest: WebSocketRequest[F]): F[WebSocketResponse[F]] =
    if (guardedSessions && !authenticationService.exists(_.acceptsOrigin(wsRequest.httpRequest)))
      Effect[F].fail(BadRequestException("WebSocket origin rejected"))
    else
      (Cookies.deviceId(wsRequest.httpRequest), wsRequest.httpRequest.pq) match {
        case (_, Root / "auth" / "activate") if authenticationService.nonEmpty =>
          authenticationService.get.activateReplacement(wsRequest)
        case (Some(deviceId), Root / "bridge" / "web-socket" / Session(sessionId)) =>
          messagingService.webSocketMessaging(
            Qsid(deviceId, sessionId),
            wsRequest.httpRequest,
            wsRequest.httpRequest.body,
            wsRequest.protocols
          )
        case _ =>
          webSocketBadRequestF
      }

  // The session id of a transport route comes from the path. One that breaks
  // the id rule matches no such route, like a request without a device id.
  private object Session {
    def unapply(segment: String): Option[SessionId] = SessionId.fromString(segment)
  }

  private val webSocketBadRequestF = {
    val error = BadRequestException(
      "Malformed request. Headers MUST contain deviceId cookie. Path MUST be '/bridge/web-socket/<session>'."
    )
    Effect[F].fail[WebSocketResponse[F]](error)
  }
}
