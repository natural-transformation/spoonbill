package spoonbill.effect

/** A cursor belongs to one concatenation. An input may also appear in a
  * longer concatenation and its observed EOF belongs to both.
  */
private[effect] object StreamConcatMachine {
  enum Input { case Open, Ended }
  enum Step { case Read, Advance, End }

  def next(input: Input, hasSuccessor: Boolean): Step = input match {
    case Input.Open => Step.Read
    case Input.Ended if hasSuccessor => Step.Advance
    case Input.Ended => Step.End
  }
}
