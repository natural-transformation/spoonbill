package spoonbill.standalone

import java.net.InetSocketAddress
import java.net.SocketAddress
import java.nio.channels.AsynchronousChannelGroup
import java.util.concurrent.Executors
import spoonbill.Context
import spoonbill.data.BytesLike
import spoonbill.effect.Effect
import spoonbill.effect.syntax._
import spoonbill.server.{spoonbillService, SpoonbillServiceConfig}
import spoonbill.server.internal.services.ManagedPageService
import spoonbill.state.{StateDeserializer, StateSerializer}
import scala.concurrent.{ExecutionContext, ExecutionContextExecutorService}
import scala.util.control.NonFatal

abstract class SpoonbillApp[F[_]: Effect, B: BytesLike, S: StateSerializer: StateDeserializer, M](
  address: SocketAddress = new InetSocketAddress("localhost", 8080),
  gracefulShutdown: Boolean = false
) {

  implicit lazy val executionContext: ExecutionContextExecutorService =
    ExecutionContext.fromExecutorService(Executors.newCachedThreadPool())

  val context: Context[F, S, M] = Context[F, S, M]

  val config: F[SpoonbillServiceConfig[F, S, M]]

  // A channel group shuts down its pool. Application callbacks can still
  // be finishing on executionContext after the last socket closes.
  private val defaultChannels = AsynchronousChannelGroup.withThreadPool(Executors.newCachedThreadPool())
  val channelGroup: AsynchronousChannelGroup = defaultChannels

  /** A fresh handle transfers to this run. Direct buildServer callers still
    * own the services they lend to listeners. Keep the public storage default.
    */
  private[spoonbill] def openPages(cfg: SpoonbillServiceConfig[F, S, M]): Option[ManagedPageService[F]] = None

  private[standalone] final def runServer(install: (SocketAddress, Thread) => () => Unit): F[Unit] =
    config.flatMap { cfg =>
      val F = Effect[F]
      val host = new StandaloneHost[F](cfg.reporter)
      F.guarantee(for {
        pages <- host.acquire(F.delay(openPages(cfg)))(handle => F.delay(handle.foreach(_.close())))
        handler <- host.acquire {
          val service = pages.fold(spoonbillService(cfg))(_.service)
          buildServer[F, B](service, address, Some(channelGroup), gracefulShutdown)
        }(_.stopServingRequests())
        bound <- F.delay(handler.localAddress)
        installed <- host.installHook {
          val hook = new Thread("spoonbill-server-shutdown") {
            override def run(): Unit = {
              import cfg.reporter.Implicit
              try cfg.reporter.info("Shutdown signal received. Stopping the server.")
              catch { case NonFatal(_) => () }
              (host.stop() *> handler.awaitShutdown()).runSyncForget
            }
          }
          install(bound, hook)
        }
        _ <- F.delay { if (installed) cfg.reporter.info(s"Server started at $bound") }
        // A failed accept loop can leave live connections behind. Retire
        // their views before the graceful wait, which reports the failure.
        _ <- handler.awaitListener().recover { case NonFatal(_) => () }
        _ <- host.stop()
        _ <- handler.awaitShutdown()
      } yield ())(host.stop())
    }

  def main(args: Array[String]): Unit = try {
    val job = runServer { (_, hook) =>
      val runtime = Runtime.getRuntime
      runtime.addShutdownHook(hook)
      () => {
        try { runtime.removeShutdownHook(hook); () }
        catch { case _: IllegalStateException => () } // JVM shutdown is already in progress.
      }
    }
    Effect[F].run(job) match {
      case Left(e)  => e.printStackTrace()
      case Right(_) =>
    }
  } finally defaultChannels.shutdown()
}
