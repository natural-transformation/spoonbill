package spoonbill.effect.proposal

import scala.concurrent.{Await, Promise}
import scala.concurrent.duration.*
import scala.util.Try
import spoonbill.effect.Effect

object Self {
  def run[F[_]](host: Host[F], selfStop: F[Unit]) = {
    given F: Effect[F] = host.effect
    def trialAt(position: String) = {
      val trial = new Native.Trial[F](host.backend)
      val reached = Promise[Unit]()
      def signal = F.flatMap(F.delay {reached.trySuccess(()); ()})(_ => selfStop)
      val input = Stream.Values[F, Int](Vector(7))
      val (result, external) = host.launch(trial.root(_ => ()){ s =>
        position match {
          case "evalMap" => s.use(input.evalMap(n => F.map(signal)(_ => n)))(_.foreach(_ => F.unit))
          case "foreach" => s.use(input)(_.foreach(_ => signal))
          case "control" => s.use(input)(_.foreach(_ => F.delay {reached.trySuccess(()); ()}))
        }
      })
      Await.result(reached.future,4.seconds)
      val finished = Try(Await.ready(result,1500.millis)).isSuccess
      println(s"${host.name} $position settled within 1.5s=$finished, result=${result.value.map(_.map(_ => "done")).toString.take(110)}")
      if (!finished) external.foreach { stop => Try(Await.ready(stop(), 2.seconds)) }
    }
    List("control","evalMap","foreach").foreach(trialAt)
  }
  def main(args:Array[String]):Unit = { run(HostMain, SELFSTOP); sys.exit(0) }
}
