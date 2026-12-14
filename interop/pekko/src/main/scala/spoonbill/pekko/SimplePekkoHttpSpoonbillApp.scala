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

import org.apache.pekko.Done
import org.apache.pekko.actor.{ActorSystem, CoordinatedShutdown}
import org.apache.pekko.http.scaladsl.Http
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.control.NonFatal
import spoonbill.server.internal.services.ManagedHttpService

abstract class SimplePekkoHttpSpoonbillApp(config: Option[PekkoHttpServerConfig] = None) {

  private val defaultSystem = ActorSystem()
  implicit val actorSystem: ActorSystem = defaultSystem

  def service: PekkoHttpService

  /** Only a fresh application-owned handle participates in host shutdown. */
  private[spoonbill] def openManagedService(): Option[ManagedHttpService[PekkoHttpService]] = None

  private def bindService(host: String, port: Int): Future[Http.ServerBinding] = {
    def listen(routes: PekkoHttpService): Future[Http.ServerBinding] = {
      val route = routes(config.getOrElse(PekkoHttpServerConfig()))
      Http().newServerAt(host, port).bindFlow(route)
    }

    if (actorSystem ne defaultSystem) defaultSystem.terminate()
    openManagedService() match {
      case None => listen(service)
      case Some(owned) =>
        owned.bind { stop =>
          val shutdown = CoordinatedShutdown(actorSystem)
          shutdown.addTask(CoordinatedShutdown.PhaseServiceUnbind, "stop-spoonbill") { () =>
            stop().map(_ => Done)(ExecutionContext.parasitic)
          }
          actorSystem.whenTerminated.onComplete(_ => stop())(ExecutionContext.parasitic)
          if (shutdown.shutdownReason().isDefined || actorSystem.whenTerminated.isCompleted) stop()
        }(listen)(binding => binding.terminate(3.seconds).map(_ => ())(ExecutionContext.parasitic))
    }
  }

  private[spoonbill] final def bind(host: String, port: Int): Future[Http.ServerBinding] = {
    val binding = try bindService(host, port)
    catch {
      case NonFatal(error) =>
        if (actorSystem eq defaultSystem) defaultSystem.terminate()
        throw error
    }
    binding.failed.foreach { error =>
      try actorSystem.log.error(error, "Unable to start Spoonbill HTTP server")
      finally if (actorSystem eq defaultSystem) defaultSystem.terminate()
    }(ExecutionContext.parasitic)
    binding
  }

  def main(args: Array[String]): Unit = {
    bind("0.0.0.0", 8080)
    ()
  }
}
