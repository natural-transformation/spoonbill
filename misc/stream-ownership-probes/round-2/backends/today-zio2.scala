package probe
import spoonbill.effect.{Effect, Stream}
import zio.*
object TodayNative { def main(a: Array[String]): Unit = { val rt = Runtime.default; given Effect[Task] = spoonbill.zio.taskEffectInstance(rt)
  val context = ZIO.scoped(for { ref <- FiberRef.make("none"); _ <- ref.set("request 7"); seen <- Ref.make(""); s <- Stream(1).mat[Task](); _ <- s.mapAsync(n => ref.get.flatMap(seen.set) *> ref.set("changed").as(n)).foreach(_ => ZIO.unit); x <- seen.get; y <- ref.get } yield s"a mapAsync effect sees '$x', afterwards the caller sees '$y'")
  val stop = for { s <- Stream(1).mat[Task](); started <- Promise.make[Nothing, Unit]; f <- s.mapAsync(n => started.succeed(()) *> ZIO.sleep(300.millis).as(n)).foreach(_ => ZIO.unit).fork; _ <- started.await *> ZIO.sleep(50.millis); t <- f.interrupt.timed } yield s"an interruption during a mapAsync effect of 300 ms returns after ${t._1.toMillis} ms"
  val order = for { log <- Ref.make(Vector.empty[String]); in <- Promise.make[Nothing, Unit]; say = (s: String) => log.update(_ :+ s)
    f <- zio.stream.ZStream.acquireReleaseWith(ZIO.succeed("db"))(_ => say("session closed")).flatMap(_ => zio.stream.ZStream.acquireReleaseWith(ZIO.succeed(1))(_ => say("rows closed")).mapZIO(_ => in.succeed(()) *> ZIO.sleep(5.seconds))).runDrain.fork
    _ <- in.await; _ <- f.interrupt; l <- log.get } yield l.mkString(", ")
  println(s"ZIO 2 streams, today | session.flatMap(rows), interrupted inside a row: ${Unsafe.unsafe { implicit u => rt.unsafe.run(order).getOrThrow() }}")
  println("ZIO 2, today | " + Unsafe.unsafe { implicit u => rt.unsafe.run(context.zipWith(stop)(_ + ". " + _)).getOrThrow() }) } }
