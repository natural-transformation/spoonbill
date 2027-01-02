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

package spoonbill.pekko

import scala.concurrent.duration._

/**
 * `wsSetupTimeout` bounds resources held before WebSocket materialization,
  * including abandoned upgrades when HTTP request timeouts are disabled. A
 * shorter configured HTTP request timeout is also respected. This deadline does
 * not replace the application's HTTP timeout handler. An uninterruptible
  * service effect may finish later and its result is released without output.
  *
  * On owned HTTP/1 listeners tlsEngine creates a fresh server-mode SSLEngine
  * per socket. Advertise only http/1.1 or omit ALPN. The limit on outstanding
  * requests includes uploads and pending finalizers. A saturated connection
  * refuses the next request with 503 and closes. Simple apps use shutdownTimeout as
  * their hard transport deadline. Embedded callers supply it to terminate.
  */
case class PekkoHttpServerConfig(
  maxRequestBodySize: Int = PekkoHttpServerConfig.DefaultMaxRequestBodySize,
  outputBufferSize: Int = PekkoHttpServerConfig.DefaultOutputBufferSize,
  wsStreamedCompletionTimeout: FiniteDuration = PekkoHttpServerConfig.DefaultWsStreamedCompletionTimeout,
  wsStreamedParallelism: Int = PekkoHttpServerConfig.DefaultWsStreamedParallelism,
  wsSetupTimeout: FiniteDuration = 30.seconds,
  wsMaxMessageBytes: Int = spoonbill.web.WebSocketLimits.DefaultMaxMessageBytes,
  tlsEngine: Option[() => javax.net.ssl.SSLEngine] = None,
  shutdownTimeout: FiniteDuration = 3.seconds,
  maxOutstandingRequestsPerConnection: Int = 64
) {
  require(maxOutstandingRequestsPerConnection > 0, "maxOutstandingRequestsPerConnection must be positive")
  require(shutdownTimeout > Duration.Zero, "shutdownTimeout must be positive")
  require(wsMaxMessageBytes > 0, "wsMaxMessageBytes must be positive")
  require(wsStreamedParallelism > 0, "wsStreamedParallelism must be positive")
  require(wsStreamedCompletionTimeout > Duration.Zero, "wsStreamedCompletionTimeout must be positive")
  require(wsSetupTimeout > Duration.Zero, "wsSetupTimeout must be positive")
}

object PekkoHttpServerConfig {
  val DefaultMaxRequestBodySize: Int                     = 8 * 1024 * 1024
  val DefaultOutputBufferSize: Int                       = 1000
  val DefaultWsStreamedCompletionTimeout: FiniteDuration = 30.seconds
  val DefaultWsStreamedParallelism: Int                  = 2
}
