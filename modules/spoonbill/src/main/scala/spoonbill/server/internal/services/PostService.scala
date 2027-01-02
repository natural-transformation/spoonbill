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
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Reporter, Stream}
import spoonbill.effect.syntax._
import spoonbill.internal.{DownloadHandoff, Frontend}
import spoonbill.internal.Frontend.DownloadFileMeta
import spoonbill.server.{HttpRequest, HttpResponse, SessionAccessDenied, WebSocketResponse}
import spoonbill.server.internal.FormDataCodec
import spoonbill.web.{Headers, Request, Response}
import scala.concurrent.ExecutionContext
import scala.util.control.NonFatal

private[spoonbill] final class PostService[F[_]: Effect](
  reporter: Reporter,
  sessionsService: SessionsService[F, _, _],
  commonService: CommonService[F],
  formDataCodec: FormDataCodec
)(implicit ec: ExecutionContext) {

  private def gone(body: Stream[F, Bytes]): F[HttpResponse[F]] =
    Effect[F].delayAsync(body.cancel()).recover { case NonFatal(_) => () }
      .map(_ => Response(Response.Status.Gone, Stream.empty[F, Bytes], Nil, contentLength = Some(0L)))

  private def live[A](page: SessionPage)(run: => F[A]): F[A] =
    sessionsService.ifLive(page)(Effect[F].fail[A](SessionsService.MissingLocalView))(run)

  private def checkedBody(page: SessionPage, body: Stream[F, Bytes]): Stream[F, Bytes] = new Stream[F, Bytes] {
    // The application cancelling an upload and the HTTP refusal share one cleanup.
    private val release = WebSocketResponse.releaseOnce[F](() => body.cancel())
    def cancel(): F[Unit] = release()
    def pull(): F[Option[Bytes]] = live(page) {
      body.pull().flatMap(chunk => live(page)(Effect[F].pure(chunk)))
    }
  }

  // A transfer can only use an existing view. Keep the frontend selected at
  // admission even if another render takes the same key while reading the body.
  private def transfer(qsid: Qsid, request: HttpRequest[F])(
    run: (SessionPage, Frontend[F], Stream[F, Bytes]) => F[HttpResponse[F]]
  ): F[HttpResponse[F]] =
    sessionsService.transportPage(qsid, request) match {
      case None => gone(request.body)
      case Some(page) =>
        sessionsService.getApp(page).flatMap {
          case None if page.reference.isEmpty      => commonService.badRequest(ErrorSessionNotFound(qsid))
          case None                                => gone(request.body)
          case Some(app) if page.reference.isEmpty => run(page, app.frontend, request.body)
          case Some(app) =>
            val input = checkedBody(page, request.body)
            run(page, app.frontend, input).recoverF {
              case SessionsService.MissingLocalView | _: SessionAccessDenied => gone(input)
            }
        }
    }

  def formData(qsid: Qsid, descriptor: String, request: HttpRequest[F]): F[HttpResponse[F]] = {

    def extractBoundary() = request.headers.collectFirst {
      case (k, v) if k.toLowerCase == "content-type" && v.contains("multipart/form-data") => v
    }.flatMap {
      _.split(';').toList
        .filter(_.contains('='))
        .map(_.split('=').toList.map(_.trim))
        .collectFirst { case "boundary" :: s :: Nil => s }
    }
      .fold(Effect[F].fail[String](new Exception("Content-Type should be `multipart/form-data`")))(Effect[F].pure)

    def parseFormData(formBytes: Bytes, boundary: String) = Effect[F].fork {
      Effect[F].delay {
        try {
          Right(formDataCodec.decode(formBytes.asBuffer, boundary))
        } catch {
          case error: Throwable =>
            Left(error)
        }
      }
    }

    transfer(qsid, request) { (page, frontend, data) =>
      for {
        formBytes       <- data.fold(Bytes.empty)(_ ++ _)
        boundary        <- extractBoundary()
        errorOrFormData <- parseFormData(formBytes, boundary)
        _               <- live(page)(frontend.resolveFormData(descriptor, errorOrFormData))
      } yield commonService.simpleOkResponse
    }
  }

  def filesInfo(qsid: Qsid, descriptor: String, request: HttpRequest[F]): F[HttpResponse[F]] = {
    def parseFilesInfo(message: String) = message
      .split("\n")
      .toList
      .map { entry =>
        val slash = entry.lastIndexOf('/')
        (entry.substring(0, slash), entry.substring(slash + 1).toLong)
      }

    transfer(qsid, request) { (page, frontend, body) =>
      for {
        message <- body.fold(Bytes.empty)(_ ++ _).map(_.asUtf8String) // file_name/size_in_bytes\n
        sizes    = if (message.isEmpty) List.empty[(String, Long)] else parseFilesInfo(message)
        _       <- live(page)(frontend.resolveFileNames(descriptor, sizes))
      } yield commonService.simpleOkResponse
    }
  }

  def downloadFile(
    qsid: Qsid, descriptor: String, request: HttpRequest[F], handoff: Option[DownloadHandoff[F]] = None
  ): F[HttpResponse[F]] =
    request.method match {
      case Request.Method.Get | Request.Method.Head =>
        transfer(qsid, request) { (page, frontend, _) =>
          live(page) {
            val selected = if (request.method == Request.Method.Head) frontend.describeFileDownload(descriptor)
                           else frontend.resolveFileDownload(descriptor, handoff)
            Effect.bookkeeping(Effect[F]).flatMap(selected) {
              case Some(DownloadFileMeta(stream, maybeLength, mimeType)) =>
                val headers = (Headers.ContentType -> mimeType) :: ("Accept-Ranges" -> "none") :: Nil
                Effect[F].pure(Response(Response.Status.Ok, stream, headers, maybeLength))
              case None => commonService.notFoundResponseF
            }
          }
        }
      case _ =>
        Effect[F].delayAsync(request.body.cancel()).recover { case NonFatal(_) => () }
          .flatMap(_ => commonService.notFoundResponseF)
    }

  def uploadFile(qsid: Qsid, descriptor: String, request: HttpRequest[F]): F[HttpResponse[F]] =
    transfer(qsid, request) { (page, frontend, body) =>
      // Observe the checked stream so a rejected chunk also settles the HTTP request.
      val (consumed, chunks) = body.handleConsumed
      live(page)(frontend.resolveFile(descriptor, chunks)) *> consumed.as(commonService.simpleOkResponse)
    }

  private def ErrorSessionNotFound(qsid: Qsid) =
    s"There is no app instance matched to $qsid"
}
