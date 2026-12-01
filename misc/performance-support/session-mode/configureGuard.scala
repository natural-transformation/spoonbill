package spoonbill.performance

import spoonbill.server.{SessionAccessControl, SessionMode, SpoonbillServiceConfig}
import spoonbill.state.StateStorage

def configureGuard[F[_], S, M](
  base: SpoonbillServiceConfig[F, S, M],
  control: SessionAccessControl[F, S],
  storage: StateStorage[F, S]
): SpoonbillServiceConfig[F, S, M] =
  base.copy(sessionMode = SessionMode.CustomGuard(control, bootstrapStorage = Some(storage)))(base.executionContext)
