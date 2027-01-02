package spoonbill.effect

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/** Compare the whole product, including distinct old and incoming handles
  * and failures. Missing, duplicate and extra rows all fail this check.
  */
object CheckAcquisition {
  import AcquisitionMachine.*, Command.*, Event.*, State.*

  private val known = new Exception("known")
  private val previous = new Exception("previous")
  private val fault = new Exception("fault")
  private val cleanup = new Exception("cleanup")

  private val states: Map[String, State[String, String]] = Map(
    "idle recipe" -> Idle("recipe"),
    "opening" -> Opening,
    "stopping" -> Stopping,
    "open held" -> Open("held"),
    "failed known" -> Failed(known),
    "releasing" -> Releasing,
    "closed ok" -> Closed(None),
    "closed previous" -> Closed(Some(previous))
  )
  private val events: Map[String, Event[String]] = Map(
    "pull" -> Pull,
    "cancel" -> Cancel,
    "read finished" -> ReadFinished,
    "acquired incoming" -> Acquired("incoming"),
    "refused fault" -> Refused(fault),
    "released ok" -> Released(None),
    "released cleanup" -> Released(Some(cleanup))
  )
  private val nextStates = states ++ Map(
    "open incoming" -> Open("incoming"),
    "failed fault" -> Failed(fault),
    "closed cleanup" -> Closed(Some(cleanup))
  )
  private val commands: Map[String, Command[String, String]] = Map(
    "start recipe" -> Start("recipe"),
    "wait for open" -> WaitForOpen,
    "wait for close" -> WaitForClose,
    "read held" -> Read("held"),
    "read incoming" -> Read("incoming"),
    "deliver" -> Deliver,
    "cancelled" -> Cancelled,
    "fail known" -> Fail(known),
    "fail fault" -> Fail(fault),
    "release held" -> Release("held"),
    "release incoming" -> Release("incoming"),
    "reply ok" -> Reply(None),
    "reply previous" -> Reply(Some(previous)),
    "notify" -> Notify,
    "ignore" -> Ignore
  )

  def main(args: Array[String]): Unit = {
    val inputs = Files.readAllLines(Path.of(args(0))).asScala.map { line =>
      line.split("\t").toList match {
        case List(before, event, next, action) =>
          val answer = step(states(before), events(event))
          require(answer == (nextStates(next), commands(action)), s"$line returned $answer")
          (before, event)
        case _ => sys.error(line)
      }
    }
    val expected = for (state <- states.keySet; event <- events.keySet) yield (state, event)
    require(inputs.size == expected.size && inputs.toSet == expected, "Incomplete acquisition table")
    println(s"Acquisition matches all ${inputs.size} Lean rows")
  }
}
