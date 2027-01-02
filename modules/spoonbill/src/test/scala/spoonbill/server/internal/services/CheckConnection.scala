package spoonbill.server.internal.services

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/** Compare the complete finite decision tables with the proved definitions. */
object CheckConnection {
  import HttpConnection.*

  def main(args: Array[String]): Unit = {
    val expected = Files.readAllLines(Path.of(args(0))).asScala.toVector
    val slots = for {
      phase <- Phase.values.toVector
      slot <- Vector(Slot.Running, Slot.Offered(()), Slot.Claimed, Slot.Releasing, Slot.Done)
      event <- Vector(Event.Offer(()), Event.Finish, Event.Claim, Event.Settle, Event.Disconnect)
    } yield {
      val (next, command) = step(phase, slot, event)
      Seq("slot", phase, slot.productPrefix, event.productPrefix, next.productPrefix, command.productPrefix).mkString("\t")
    }
    val bits = Vector(true, false)
    val input = for {
      phase <- Phase.values.toVector
      ws <- bits
      uploading <- bits
      running <- bits
    } yield Seq("input", phase, ws, uploading, running, admit(phase, ws), endInput(phase, ws, uploading, running)).mkString("\t")
    val drain = for {
      phase <- Phase.values.toVector
      busy <- bits
    } yield Seq("drain", phase, busy, drained(phase, busy)).mkString("\t")
    val counts = Vector(0, 1, 2, 63, 64, Int.MaxValue - 1, Int.MaxValue)
    val capacity = for {
      phase <- Phase.values.toVector
      ws <- bits
      slots <- counts
      uploadsOnly <- counts
      limit <- Vector(1, 2, 64, Int.MaxValue)
    } yield Seq("permit", phase, ws, slots, uploadsOnly, limit, permit(phase, ws, slots, uploadsOnly, limit)).mkString("\t")
    val tls = Handshake.values.toVector.map { state =>
      Seq("tls", state, negotiate(state, Signal.Verify), negotiate(state, Signal.Stop)).mkString("\t")
    }
    val actual = slots ++ input ++ drain ++ capacity ++ tls
    require(actual.sorted == expected.sorted,
      s"Connection table differs. Scala only ${actual.diff(expected).take(5)}, Lean only ${expected.diff(actual).take(5)}")
    println(s"Connection lifetime matched ${actual.size} Lean decisions")
  }
}
