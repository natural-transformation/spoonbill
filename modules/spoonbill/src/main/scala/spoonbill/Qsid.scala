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

import spoonbill.core.security.{DeviceId, SessionId, ViewKey}

/**
 * Qualified Session Identifier
 */
case class Qsid(deviceId: DeviceId, sessionId: SessionId) {
  // Java code and the case class mirror (`fromProduct`) can pass a missing id.
  // Each id is a class that checked its rule when it was made, so only a
  // missing one is left to refuse.
  locally {
    require(deviceId != null && sessionId != null, "Not a qualified session id")
  }

  /** The key of this view in state storage and in the browser authentication providers. */
  lazy val viewKey: ViewKey = ViewKey(deviceId, sessionId)

  // For messages only. Two pairs can print the same: use `viewKey` as a key.
  override lazy val toString: String =
    s"${deviceId.value}-${sessionId.value}"
}

object Qsid {

  /**
   * For ids known to be valid, such as literals in tests. Throws
   * `IllegalArgumentException` for an invalid id; parse ids from a request with
   * `DeviceId.fromString` and `SessionId.fromString` instead.
   */
  def of(deviceId: String, sessionId: String): Qsid = {
    val device = DeviceId
      .fromString(deviceId)
      .getOrElse(throw new IllegalArgumentException("A device id is 1 to 128 ASCII letters, digits or ._~-"))
    val session = SessionId
      .fromString(sessionId)
      .getOrElse(
        throw new IllegalArgumentException("A session id is 1 to 60 ASCII letters, digits or ._~-, and not . or ..")
      )
    Qsid(device, session)
  }
}
