package spoonbill.standalone

import java.net.InetSocketAddress
import java.net.SocketAddress
import java.nio.channels.AsynchronousChannelGroup
import java.util.concurrent.{CountDownLatch, Executors}
import spoonbill.Context
import spoonbill.data.BytesLike
import spoonbill.effect.Effect
import spoonbill.effect.syntax._
import spoonbill.http.HttpServer
import spoonbill.server.{spoonbillService, ManagedSpoonbillService, SpoonbillServiceConfig}
import spoonbill.state.{StateDeserializer, StateSerializer}
import scala.concurrent.{ExecutionContext, ExecutionContextExecutorService}
import scala.util.control.NonFatal
import scala.concurrent.duration.*

abstract class SpoonbillApp[F[_]: Effect, B: BytesLike, S: StateSerializer: StateDeserializer, M](
  address: SocketAddress = new InetSocketAddress("localhost", 8080),
  gracefulShutdown: Boolean = false,
  maxHttp10ResponseBytes: Int = 8 * 1024 * 1024,
  http10ResponseTimeout: FiniteDuration = 30.seconds,
  maxHttp10StagingBytes: Long = HttpServer.defaultHttp10StagingBytes
) {

  implicit lazy val executionContext: ExecutionContextExecutorService =
    ExecutionContext.fromExecutorService(Executors.newCachedThreadPool())

  val context: Context[F, S, M] = Context[F, S, M]

  val config: F[SpoonbillServiceConfig[F, S, M]]

  // A channel group shuts down its pool. Application callbacks can still
  // be finishing on executionContext after the last socket closes.
  private lazy val defaultChannels = AsynchronousChannelGroup.withThreadPool(Executors.newCachedThreadPool())
  def channelGroup: AsynchronousChannelGroup = defaultChannels

  /** None opens the default managed service for this run. Override with
    * Some(storage.open(cfg, timer)) to choose a storage namespace. Keep the
    * borrowed timer and workers alive until the run ends. For a service shared
    * by several listeners, own the handle outside the application and lend
    * its service to buildServer instead.
    */
  protected def openPages(cfg: SpoonbillServiceConfig[F, S, M]): Option[ManagedSpoonbillService[F]] = None

  private[standalone] final def runServer(install: (SocketAddress, Thread) => () => Unit): F[Unit] =
    config.flatMap { cfg =>
      val F = Effect[F]
      val host = new StandaloneHost[F](cfg.reporter)
      F.guarantee(for {
        pages <- host.open(openPages(cfg).getOrElse(spoonbillService(cfg)))
        handler <- host.acquire {
          HttpServer.withConnection[F, B](address, group = Some(channelGroup), gracefulShutdown = gracefulShutdown,
            maxHttp10ResponseBytes = maxHttp10ResponseBytes, http10ResponseTimeout = http10ResponseTimeout,
            maxHttp10StagingBytes = maxHttp10StagingBytes)(
            serveRequests(pages.service, () => host.accepting(pages)))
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
        _ <- if (installed) host.announce(pages)(cfg.reporter.info(s"Server started at $bound")) else F.unit
        _ <- host.serve(pages, handler.awaitListener(), handler.awaitShutdown())
      } yield ())(host.stop())
    }

  /** Run with a JVM shutdown hook. The caller owns the channel group and
    * effect runtime across evaluations. Cancellation releases this run's
    * listener and managed page service. Each evaluation
    * keeps the JVM alive until the run ends, even with no connections.
    */
  final def runServer(): F[Unit] = Effect[F].delayAsync {
    val F = Effect[F]
    val ended = new CountDownLatch(1)
    // The channel group can wait for clients on daemon threads. Start
    // the keeper inside the guarantee so cancellation cannot strand it.
    F.guarantee(F.delayAsync {
      val keeper = new Thread(() => ended.await(), "spoonbill-server")
      keeper.setDaemon(false)
      keeper.start()
      serveWithHook()
    })(F.delay(ended.countDown()))
  }

  private def serveWithHook(): F[Unit] =
    runServer { (_, hook) =>
      val runtime = Runtime.getRuntime
      runtime.addShutdownHook(hook)
      () => {
        try { runtime.removeShutdownHook(hook); () }
        catch { case _: IllegalStateException => () } // JVM shutdown is already in progress.
      }
    }

  /** Process entry point. A failed start or run exits the JVM with status 1.
    * Use runServer() instead when sharing the JVM with other applications.
    */
  def main(args: Array[String]): Unit =
    runToEnd() match {
      case Left(error) =>
        try error.printStackTrace()
        finally sys.exit(1)
      case Right(_) => ()
    }

  private[standalone] final def runToEnd(): Either[Throwable, Unit] = {
    // Keep returned errors as values. An effect can return an interruption
    // that would escape a NonFatal handler if rethrown.
    var result: Either[Throwable, Unit] = Right(())
    // The main thread itself keeps this run alive.
    try result = Effect[F].run(serveWithHook())
    catch {
      case interrupted: InterruptedException =>
        Thread.currentThread().interrupt()
        result = Left(interrupted)
      // Some runtimes throw linkage failures such as a missing driver.
      case error if NonFatal(error) || error.isInstanceOf[LinkageError] => result = Left(error)
    } finally {
      try defaultChannels.shutdown()
      catch {
        case cleanup if NonFatal(cleanup) || cleanup.isInstanceOf[LinkageError] => result match {
          case Left(error) => if (cleanup ne error) error.addSuppressed(cleanup)
          case Right(_)    => result = Left(cleanup)
        }
      }
    }
    result
  }
}
