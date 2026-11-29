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

import spoonbill.core.security.DeviceId as ValidDeviceId
import spoonbill.web.Request.Head

private[spoonbill] object Cookies {
  val DeviceId = "deviceId"

  /** The request's device id; `None` when the cookie is missing or breaks the id rule. */
  def deviceId(request: Head): Option[ValidDeviceId] = request.cookie(DeviceId).flatMap(ValidDeviceId.fromString)
}
