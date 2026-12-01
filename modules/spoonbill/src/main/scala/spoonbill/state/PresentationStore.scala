package spoonbill.state

import spoonbill.core.security.{DeviceId, SessionId}

/** The session runtime can bootstrap and load presentation. Its owner determines how it is retired. */
trait PresentationStore[F[_], S] {
  def exists(deviceId: DeviceId, sessionId: SessionId): F[Boolean]
  def create(deviceId: DeviceId, sessionId: SessionId, topLevelState: S): F[StateManager[F]]
  def get(deviceId: DeviceId, sessionId: SessionId): F[StateManager[F]]
}
