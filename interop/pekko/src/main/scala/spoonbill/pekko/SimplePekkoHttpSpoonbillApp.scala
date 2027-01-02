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
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal
import spoonbill.server.{ActorHttpBinding, ManagedHttpRoutes}
import spoonbill.server.internal.services.ActorTcpListener

abstract class SimplePekkoHttpSpoonbillApp(config: Option[PekkoHttpServerConfig] = None) {

  // Fail before allocating a system that would keep an unbound app alive.
  ActorTcpListener.requireSupportedRuntime()
  private val defaultSystem = ActorSystem()
  implicit val actorSystem: ActorSystem = defaultSystem

  /** Return borrowed routes or open a fresh managed handle for this run.
    * The app owns the handle and stops its listener on page service loss.
    */
  def service: PekkoHttpService | ManagedHttpRoutes[PekkoHttpService]

  private def bindService(host: String, port: Int): Future[ActorHttpBinding] = {
    val settings = config.getOrElse(PekkoHttpServerConfig())
    def listen(routes: PekkoHttpService): Future[ActorHttpBinding] =
      routes.bind(host, port, settings)

    if (actorSystem ne defaultSystem) defaultSystem.terminate()
    service match {
      case owned: ManagedHttpRoutes[PekkoHttpService] =>
        val binding = owned.bind { stop =>
          val shutdown = CoordinatedShutdown(actorSystem)
          shutdown.addTask(CoordinatedShutdown.PhaseServiceUnbind, "stop-spoonbill") { () =>
            stop.unbind().map(_ => Done)(ExecutionContext.parasitic)
          }
          actorSystem.whenTerminated.onComplete(_ => stop())(ExecutionContext.parasitic)
          if (shutdown.shutdownReason().isDefined || actorSystem.whenTerminated.isCompleted) stop()
        }(listen)(binding => binding.terminate(settings.shutdownTimeout))
        if (actorSystem eq defaultSystem) binding.foreach { _ =>
          owned.termination.onComplete(_ => defaultSystem.terminate())(ExecutionContext.parasitic)
        }(ExecutionContext.parasitic)
        binding
      case routes: PekkoHttpService =>
        val binding = listen(routes)
        val shutdown = CoordinatedShutdown(actorSystem)
        shutdown.addTask(CoordinatedShutdown.PhaseServiceUnbind, "stop-spoonbill-listener") { () =>
          binding.flatMap(_.terminate(settings.shutdownTimeout))(ExecutionContext.parasitic)
            .map(_ => Done)(ExecutionContext.parasitic)
        }
        binding
    }
  }

  /** Start this application at a custom address. Terminating just the
    * binding leaves the service owned by the application.
    */
  protected[spoonbill] final def bind(host: String, port: Int): Future[ActorHttpBinding] = {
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
