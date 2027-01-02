package spoonbill.internal

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/** Check all states and events with different old and incoming receipts. */
object CheckDownloadRelease {
  import DownloadMachine.*, State.*, Event.*, Command.*

  def main(args: Array[String]): Unit = {
    val states: Map[String, State[String, String]] = Map(
      "available file" -> Available("file"),
      "serving file" -> Serving("file"),
      "exhausted" -> Exhausted,
      "canceled first" -> Canceled("first")
    )
    val nextStates = states.updated("canceled next", Canceled("next"))
    val events = Map("claim" -> Claim, "eof" -> Eof, "stop" -> Stop("next"), "cancel" -> Cancel("next"))
    val commands = Map("claimed" -> Claimed, "retire" -> Retire, "dispatch file" -> Dispatch("file"),
      "release file" -> Release("file"), "join first" -> Join("first"), "ignore" -> Ignore)

    val claims = Map("ready" -> DownloadHandoff.State.Ready, "held original" -> DownloadHandoff.State.Held("original"),
      "done" -> DownloadHandoff.State.Done)
    val replies = Map("register" -> DownloadHandoff.Event.Register("next"), "same" -> DownloadHandoff.Event.Finish(true),
      "abandoned" -> DownloadHandoff.Event.Finish(false))
    val results = claims.updated("held next", DownloadHandoff.State.Held("next"))
    val decisions = Map("accept" -> DownloadHandoff.Command.Accept, "transfer" -> DownloadHandoff.Command.Transfer,
      "ignore" -> DownloadHandoff.Command.Ignore, "stop original" -> DownloadHandoff.Command.Stop("original"))

    val inputs = Files.readAllLines(Path.of(args(0))).asScala.map { line =>
      line.split("\t").toList match {
        case List(before, event, next, action) if claims.contains(before) =>
          val answer = DownloadHandoff.step(claims(before), replies(event))
          require(answer == (results(next), decisions(action)), s"$line returned $answer")
          (before, event)
        case List(before, event, next, action) =>
          val answer = step(states(before), events(event))
          require(answer == (nextStates(next), commands(action)), s"$line returned $answer")
          (before, event)
        case _ => sys.error(line)
      }
    }
    val expected = (for (state <- states.keySet; event <- events.keySet) yield (state, event)) ++
      (for (state <- claims.keySet; event <- replies.keySet) yield (state, event))
    require(inputs.size == expected.size && inputs.toSet == expected, "Incomplete download release table")
    println(s"Download release matches all ${inputs.size} Lean rows")
  }
}
