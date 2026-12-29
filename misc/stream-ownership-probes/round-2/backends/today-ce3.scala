package probe
import cats.effect.{IO, IOLocal}
import cats.effect.unsafe.implicits.global
import scala.concurrent.duration.*
import spoonbill.effect.{Effect, Stream}
object TodayNative { def main(a: Array[String]): Unit = { given Effect[IO] = spoonbill.cats.withDefaultRuntime
  val context = for { ref <- IOLocal("none"); _ <- ref.set("request 7"); seen <- IO.ref(""); s <- Stream(1).mat[IO](); _ <- s.mapAsync(n => ref.get.flatMap(seen.set) *> ref.set("changed").as(n)).foreach(_ => IO.unit); x <- seen.get; y <- ref.get } yield s"a mapAsync effect sees '$x', afterwards the caller sees '$y'"
  val stop = for { s <- Stream(1).mat[IO](); started <- IO.deferred[Unit]; f <- s.mapAsync(n => started.complete(()) *> IO.sleep(300.millis).as(n)).foreach(_ => IO.unit).start; _ <- started.get *> IO.sleep(50.millis); t <- f.cancel.timed } yield s"an interruption during a mapAsync effect of 300 ms returns after ${t._1.toMillis} ms"
  val order = for { log <- IO.ref(Vector.empty[String]); in <- IO.deferred[Unit]; say = (s: String) => log.update(_ :+ s)
    f <- fs2.Stream.bracket(IO.pure("db"))(_ => say("session closed")).flatMap(_ => fs2.Stream.bracket(IO.pure(1))(_ => say("rows closed")).evalMap(_ => in.complete(()) *> IO.sleep(5.seconds))).compile.drain.start
    _ <- in.get; _ <- f.cancel; l <- log.get } yield l.mkString(", ")
  println(s"fs2, today | session.flatMap(rows), interrupted inside a row: ${order.unsafeRunSync()}")
  println("Cats Effect 3, today | " + context.flatMap(x => stop.map(y => s"$x. $y")).unsafeRunSync()) } }
