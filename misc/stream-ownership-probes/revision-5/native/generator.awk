# The archived generator is private to Programs. Reuse its plan, handle
# ledger and independent ordering oracle without loading its interpreter.
BEGIN { print "package spoonbill.effect.scoped" }
/^import / { print }
/^  private val threads:/ {
  print "private[scoped] abstract class NativeGenerator[F[_]](protected val F: spoonbill.effect.Effect[F]) {"
  print "  protected type Plan = Stream[F, Int]"
  print "  private object rules { val inner = true }"
  started = 1
}
/^  private var shown/ { ended = 1 }
started && !ended {
  # Let the diagnostic vary how a simulated effect delivers its error.
  sub(/^  final class Ledger\(/, "  class Ledger(")
  sub(/^  private val threads:/, "  protected val threads:")
  sub(/^  private def soon\(/, "  protected def soon(")
  sub(/^  private def source\(/, "  protected def source(")
  sub(/^  private def program\(/, "  protected def program(")
  print
}
END {
  if (!started || !ended) exit 1
  print "}"
}
