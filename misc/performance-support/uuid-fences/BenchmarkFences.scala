// Compiled only into a checkout whose view fence names its view by a UUID,
// next to a benchmark fixture that builds fences through this object.
// fence-layout.sh tells such a checkout apart. Both helpers give one view's
// fences, so both sides measure the same work.
package spoonbill.state

import java.util.UUID
import spoonbill.Qsid
import spoonbill.core.security.Identifiers.{ViewOwnerId, ViewSessionId}
import spoonbill.core.security.Versions.ViewOwnershipEpoch
import spoonbill.core.security.ViewFence

object BenchmarkFences {
  def fence(qsid: Qsid, owner: UUID, epoch: Long): ViewFence = ViewFence(
    ViewSessionId.fromUuid(new UUID(0L, 1L)),
    ViewOwnerId.fromUuid(owner),
    ViewOwnershipEpoch.fromLong(epoch).toOption.get
  )
}
