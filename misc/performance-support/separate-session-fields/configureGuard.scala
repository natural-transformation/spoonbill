package spoonbill.performance

import spoonbill.effect.Effect
import spoonbill.server.internal.services.{PageService, SessionsService}
import spoonbill.server.{SessionAccessControl, SpoonbillServiceConfig}
import spoonbill.state.{StateDeserializer, StateSerializer, StateStorage}

private[performance] def configureGuard[F[_]: Effect, S: StateSerializer: StateDeserializer, M](
  base: SpoonbillServiceConfig[F, S, M],
  control: SessionAccessControl[F, S],
  storage: StateStorage[F, S]
): SessionsService[F, S, M] = {
  val config = base.copy(sessionAccessControl = Some(control), stateStorage = storage)(base.executionContext)
  new SessionsService(config, new PageService(config))
}
