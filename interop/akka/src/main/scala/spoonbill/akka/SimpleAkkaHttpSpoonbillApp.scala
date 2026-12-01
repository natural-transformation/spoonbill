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

package spoonbill.akka

import akka.actor.ActorSystem
import akka.http.scaladsl.Http

abstract class SimpleAkkaHttpSpoonbillApp(config: Option[AkkaHttpServerConfig] = None) {

  implicit val actorSystem: ActorSystem = ActorSystem()

  def service: AkkaHttpService

  def main(args: Array[String]): Unit = {
    val route = service(config.getOrElse(AkkaHttpServerConfig()))
    Http().newServerAt("0.0.0.0", 8080).bindFlow(route)
    ()
  }
}
