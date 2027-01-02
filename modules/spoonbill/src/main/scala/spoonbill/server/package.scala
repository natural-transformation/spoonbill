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

package spoonbill

import java.nio.charset.StandardCharsets
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*
import spoonbill.core.security.DeviceId
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Stream}
import spoonbill.effect.syntax.*
import spoonbill.effect.io.FileIO
import spoonbill.server.internal.{FormDataCodec, SpoonbillServiceImpl}
import spoonbill.server.internal.services.*
import spoonbill.state.{StateDeserializer, StateSerializer}
import spoonbill.state.ownership.PageStore
import spoonbill.web.{Headers, MimeTypes, Request, Response}
import spoonbill.web.Request.Head

package object server {

  type HttpRequest[F[_]]  = Request[Stream[F, Bytes]]
  type HttpResponse[F[_]] = Response[Stream[F, Bytes]]

  object HttpResponse {

    final val defaultHeaders = Seq(Headers.ContentType -> MimeTypes.`text/plain`)

    def apply[F[_]: Effect](status: Response.Status, headers: Seq[(String, String)]): F[HttpResponse[F]] =
      Effect[F].pure(
        Response(
          status = status,
          body = Stream.empty,
          headers = headers,
          contentLength = None
        )
      )

    def apply[F[_]: Effect](
      status: Response.Status,
      bodyBytes: Array[Byte],
      headers: Seq[(String, String)]
    ): F[HttpResponse[F]] =
      Stream(Bytes.wrap(bodyBytes))
        .mat[F]()
        .map { stream =>
          Response(
            status = status,
            body = stream,
            headers = headers,
            contentLength = Some(bodyBytes.length.toLong)
          )
        }

    def apply[F[_]: Effect](
      status: Response.Status,
      text: String,
      headers: Seq[(String, String)] = defaultHeaders
    ): F[HttpResponse[F]] = {
      val bodyBytes = text.getBytes(StandardCharsets.UTF_8)
      apply(status, bodyBytes, headers)
    }

    /** Prepare a 200 response using the file's own framing decision. */
    def file[F[_]: Effect](download: FileIO.Download, mimeType: String = MimeTypes.`application/octet-stream`): HttpResponse[F] =
      Response(Response.Status.Ok, download.stream[F](), Seq(Headers.ContentType -> mimeType), download.length)

    def ok[F[_]: Effect](text: String, headers: Seq[(String, String)] = defaultHeaders): F[HttpResponse[F]] =
      apply(Response.Status.Ok, text, headers)

    def badRequest[F[_]: Effect](text: String, headers: Seq[(String, String)] = defaultHeaders): F[HttpResponse[F]] =
      apply(Response.Status.BadRequest, text, headers)

    def seeOther[F[_]: Effect](location: String): F[HttpResponse[F]] =
      apply(Response.Status.SeeOther, headers = Seq(Headers.Location -> location))
  }

  final case class WebSocketRequest[F[_]](httpRequest: Request[Stream[F, Bytes]], protocols: Seq[String])

  type StateLoader[F[_], S] = (DeviceId, Head) => F[S]

  /** Open one application with bounded, process-local page ownership.
    * Lend its service to listeners and close the handle when the application
    * stops. BrowserAuth keeps its coordinator-owned presentation storage.
    * For shared pages or custom limits use PageStorage.open instead.
    */
  def spoonbillService[F[_]: Effect, S: StateSerializer: StateDeserializer, M](
    config: SpoonbillServiceConfig[F, S, M]
  ): ManagedSpoonbillService[F] = PageStorage.openDefault(config)

  /** Internal assembly for managed pages, BrowserAuth and key-only test fixtures. */
  private[spoonbill] def buildSpoonbillService[F[_]: Effect, S: StateSerializer: StateDeserializer, M](
    config: SpoonbillServiceConfig[F, S, M],
    pageStore: Option[PageStore[F]],
    idleTiming: Option[SessionsService.IdleTiming[F]] = None,
    requiredTiming: Option[SessionsService.RequiredTiming[F]] = None,
    guardedPages: Option[ManagedPageService.GuardedPages[F]] = None,
    suppliedStorage: Option[spoonbill.state.StateStorage[F, S]] = None
  ): SpoonbillService[F] = {

    require(
      config.sessionMode.accessControl.isEmpty || (config.webSocketEnabled && !config.webSocketCompressionEnabled),
      "Guarded sessions require uncompressed WebSocket transport"
    )

    implicit val exeContext: ExecutionContext = config.executionContext

    val commonService   = new CommonService[F]()
    val filesService    = new FilesService[F](commonService, config.staticResourceLimits)
    val pageService     = new PageService[F, S, M](config, guardedPages.fold(0L)(_.retryMillis))
    val sessionsService =
      new SessionsService[F, S, M](config, pageService, requiredTiming, idleTiming,
        pageStore = pageStore, guardedPages = guardedPages, suppliedStorage = suppliedStorage)
    val messagingService =
      new MessagingService[F](
        config.reporter,
        commonService,
        sessionsService,
        config.compressionSupport,
        // How long a long poll waits: one rule, which the page configuration names too.
        PollAdmissionMachine.pollWaitMillis(config.longPollingWait.toMillis, config.sessionIdleTimeout.toMillis).millis,
        config.webSocketCompressionEnabled
      )
    val formDataCodec = new FormDataCodec
    val postService   = new PostService[F](config.reporter, sessionsService, commonService, formDataCodec)
    val ssrService    = new ServerSideRenderingService[F, S, M](sessionsService, pageService, config)
    val authenticationService = config.sessionMode.completionConfig.map(value =>
      new AuthenticationCompletionService[F](value, config.rootPath.mkString.stripSuffix("/") + "/")
    )

    new SpoonbillServiceImpl[F](
      config.http,
      commonService,
      filesService,
      messagingService,
      postService,
      ssrService,
      authenticationService,
      config.sessionMode.bridge,
      config.contentSecurityPolicy
    )
  }

}
