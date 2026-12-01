package spoonbill.performance

import spoonbill.server.{SessionAccessControl, SpoonbillServiceConfig}
import spoonbill.state.StateStorage

def configureGuard[F[_], S, M](
  base: SpoonbillServiceConfig[F, S, M],
  control: SessionAccessControl[F, S],
  storage: StateStorage[F, S]
): SpoonbillServiceConfig[F, S, M] =
  base.copy(sessionAccessControl = Some(control), stateStorage = storage)(base.executionContext)
