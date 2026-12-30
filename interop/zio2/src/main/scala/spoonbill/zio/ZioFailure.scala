package spoonbill.zio

import _root_.zio.Cause

/** Every observer of a ZIO cause selects the same primary error. Native
  * squash can hide a defect behind an interrupted sibling. Leave pure
  * interruption and empty causes to the owner of the operation.
  */
private[zio] object ZioFailure {
  def primary[E](cause: Cause[E])(unliftError: E => Throwable): Option[Throwable] =
    cause.failureOption.map(unliftError).orElse(cause.dieOption)
}
