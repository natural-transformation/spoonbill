package spoonbill.performance

import spoonbill.core.auth.BrowserPolicy
import spoonbill.effect.Effect
import spoonbill.server.{AuthenticationCompletionConfig, SessionAccessControl, SessionMode, SpoonbillServiceConfig}
import spoonbill.server.internal.services.{PageService, SessionsService}
import spoonbill.state.{StateDeserializer, StateSerializer, StateStorage}

// Keep the historical one-entry fixture and the same getApp retirement check.
// Only this internal lifecycle benchmark supplies storage by session key.
private[performance] def configureGuard[F[_]: Effect, S: StateSerializer: StateDeserializer, M](
  base: SpoonbillServiceConfig[F, S, M],
  control: SessionAccessControl[F, S],
  storage: StateStorage[F, S]
): SessionsService[F, S, M] = {
  val completion = AuthenticationCompletionConfig[F](
    BrowserPolicy.parse("binding", "session", Set("http://localhost"), false, 60, None).toOption.get,
    (_, _) => Effect[F].pure(None),
    (_, _) => Effect[F].pure(())
  )
  val config = base.copy(sessionMode = SessionMode.CustomGuard(control, Some(completion)))(base.executionContext)
  new SessionsService(config, new PageService(config), suppliedStorage = Some(storage))
}
