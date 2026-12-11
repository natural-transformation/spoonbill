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

package spoonbill.server

import spoonbill.{Context, Extension, Router}
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Reporter}
import spoonbill.state.IdGenerator
import spoonbill.web.{Path, PathAndQuery}
import avocet.Document
import scala.concurrent.ExecutionContext
import scala.concurrent.duration._

case class SpoonbillServiceConfig[F[_], S, M](
  stateLoader: StateLoader[F, S],
  sessionMode: SessionMode[F, S] = SessionMode.Legacy[F, S](),
  http: PartialFunction[HttpRequest[F], F[HttpResponse[F]]] = PartialFunction.empty[HttpRequest[F], F[HttpResponse[F]]],
  router: Router[F, S] = Router.empty[F, S],
  rootPath: Path = PathAndQuery.Root,
  document: S => Document.Node[Context.Binding[F, S, M]] =
    (_: S) => avocet.dsl.html.Html(),
  connectionLostWidget: Document.Node[Context.Binding[F, S, M]] =
    SpoonbillServiceConfig.defaultConnectionLostWidget[Context.Binding[F, S, M]],
  extensions: List[Extension[F, S, M]] = Nil,
  idGenerator: IdGenerator[F] = IdGenerator.default[F](),
  heartbeatInterval: FiniteDuration = 5.seconds,
  reporter: Reporter = Reporter.PrintReporter,
  recovery: PartialFunction[Throwable, S => S] = PartialFunction.empty[Throwable, S => S],
  sessionIdleTimeout: FiniteDuration = 60.seconds,
  delayedRender: FiniteDuration = 0.seconds,
  // The page counts its heartbeats that have no reply yet. At each
  // heartbeatInterval it adds one: below the limit it sends that heartbeat,
  // and at the limit it reloads instead. A reply takes one off the count.
  // So with the default, 2, a WebSocket page sends a heartbeat and reloads
  // at the next interval if no reply has come. A long-polling page first
  // polls again at the limit, and reloads at the next limit unless a reply
  // came or a heartbeat failed in between. A heartbeat fails when its
  // request fails or is still open at the next interval. It is not counted:
  // it is a failed poll, so a page whose link is down shows the
  // connection-lost notice and does not reload. A limit below 2 is refused:
  // with 1 the page would reload without ever sending a heartbeat. `None`
  // turns the limit off: the page still sends heartbeats, and the server
  // does not answer them.
  heartbeatLimit: Option[Int] = Some(2),
  presetIds: Boolean = false,
  webSocketEnabled: Boolean = true,
  webSocketProtocolsEnabled: Boolean = true,
  compressionSupport: Option[DeflateCompressionService[F]] =
    None, // users should use java.util.zip.{Deflater, Inflater} in their service to make sure of the right compression format
  webSocketCompressionEnabled: Boolean = false,
  staticResourceLimits: StaticResourceLimits = StaticResourceLimits(),
  timerSettings: spoonbill.timer.TimerSettings = spoonbill.timer.TimerSettings(),
  // How long a long poll waits for a frame at most before it is answered with
  // 204. Never more than half of sessionIdleTimeout. A proxy whose read timeout
  // is shorter than this wait breaks long polling: set this below it.
  longPollingWait: FiniteDuration = 15.seconds,
  // Built once per rendered or recovery document. Only Spoonbill's bootstrap
  // scripts receive this nonce. A builder failure fails the page request.
  contentSecurityPolicy: Option[ScriptNonce => ContentSecurityPolicy] = None
)(implicit val executionContext: ExecutionContext) {
  // The constructor runs for `apply`, `new` and `copy`, so a configuration
  // with a heartbeat limit below 2 fails when it is built.
  require(heartbeatLimit.forall(_ >= 2), "heartbeatLimit must be None or at least 2")
}

object SpoonbillServiceConfig {

  def defaultConnectionLostWidget[MiscType]: Document.Node[MiscType] = {
    import avocet.dsl._
    import avocet.dsl.html._
    optimize {
      div(
        position @= "fixed",
        top @= "0",
        left @= "0",
        right @= "0",
        backgroundColor @= "lightyellow",
        borderBottom @= "1px solid black",
        padding @= "10px",
        "Connection lost. Waiting to resume."
      )
    }
  }
}

case class DeflateCompressionService[F[_]: Effect](
  decoder: Bytes => F[String],
  encoder: String => F[Bytes]
)
