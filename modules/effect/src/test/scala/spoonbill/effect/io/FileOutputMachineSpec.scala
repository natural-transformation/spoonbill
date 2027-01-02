package spoonbill.effect.io

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.effect.io.FileOutputMachine.*
import spoonbill.effect.io.FileOutputMachine.Command.*
import spoonbill.effect.io.FileOutputMachine.Event.*
import spoonbill.effect.io.FileOutputMachine.State.*

final class FileOutputMachineSpec extends AnyFlatSpec with Matchers {

  // One row per state. The columns are the events in their declared order.
  private val rows = List(
    //          Start                Opened               Write                Written              Release
    Unused   -> List(Opening -> Proceed,  Unused -> Refuse,    Unused -> Refuse,    Unused -> Refuse,    Released -> Ignore),
    Opening  -> List(Opening -> Refuse,   Fresh -> Proceed,     Opening -> Refuse,   Opening -> Refuse,   Released -> Ignore),
    Fresh    -> List(Fresh -> Refuse,     Fresh -> Refuse,     Writing -> Begin,    Fresh -> Refuse,     Released -> Close),
    Idle     -> List(Idle -> Refuse,      Idle -> Refuse,      Writing -> Proceed,  Idle -> Refuse,      Released -> Close),
    Writing  -> List(Writing -> Refuse,   Writing -> Refuse,   Writing -> Refuse,   Idle -> Proceed,     Released -> Ignore),
    Released -> List(Released -> Refuse,  Released -> Close,   Released -> Refuse,  Released -> Close,   Released -> Ignore)
  )

  "FileOutputMachine" should "answer every event in every state" in {
    rows.map(_._1) shouldBe State.values.toList
    rows.foreach { case (_, answers) => answers.size shouldBe Event.values.length }
    for {
      (state, answers) <- rows
      (event, answer)  <- Event.values.toList.zip(answers)
    } withClue(s"$state, $event: ")(step(state, event) shouldBe answer)
  }

  /** What happens to the file, in order. */
  private enum Act { case Open, Begin, End, Close }

  /** One writer of two chunks. The cleanup of a cancellation comes before the given step of the writer. */
  private def history(cleanupAt: Int): List[Act] = {
    var state = Opening
    var acts  = List.empty[Act]
    var steps = 0
    def send(event: Event): Command = {
      val (next, command) = step(state, event)
      state = next
      if (command == Close) acts ::= Act.Close
      command
    }
    def writer[A](body: => A): A = {
      if (steps == cleanupAt) send(Release)
      steps += 1
      body
    }
    def chunk(): Boolean = Set(Begin, Proceed).contains(writer(send(Write))) && {
      writer { acts ::= Act.Begin }
      writer { acts ::= Act.End }
      writer(send(Written)) == Proceed
    }
    writer { acts ::= Act.Open }
    if (writer(send(Opened)) == Proceed && chunk() && chunk()) writer(send(Release))
    writer(())
    acts.reverse
  }

  it should "close the file once, and never during a write, wherever cleanup comes" in {
    val file                = Act.Open
    val (begin, end, close) = (Act.Begin, Act.End, Act.Close)
    (0 to 12).map(history).distinct shouldBe List(
      List(file, close),
      List(file, begin, end, close),
      List(file, begin, end, begin, end, close)
    )
  }
}
