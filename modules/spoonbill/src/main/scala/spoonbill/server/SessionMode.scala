package spoonbill.server

import spoonbill.auth.BrowserSecurityBundle

/** Chooses the session authority and the owner of its presentation storage. */
sealed trait SessionMode[F[_], S] {
  private[spoonbill] final def accessControl: Option[SessionAccessControl[F, S]] = this match {
    case SessionMode.Legacy()               => None
    case SessionMode.CustomGuard(access, _) => Some(access)
    case SessionMode.BrowserAuth(bundle)    => Some(bundle.access)
  }

  private[spoonbill] final def completionConfig: Option[AuthenticationCompletionConfig[F]] = this match {
    case SessionMode.Legacy()                   => None
    case SessionMode.CustomGuard(_, completion) => completion
    case SessionMode.BrowserAuth(bundle)        => Some(bundle.completion)
  }
}

object SessionMode {
  /** Unguarded sessions. Supply custom storage through PageStorage.open. */
  final case class Legacy[F[_], S]() extends SessionMode[F, S]

  /** Supply a completion policy for allowed WebSocket origins. The store
    * enforces the fresh page deadline even after prepareHttp. The default
    * discards retired pages. Choose an explicit PageStorage for bounded
    * recovery or projected snapshots.
    */
  final case class CustomGuard[F[_], S](
    access: SessionAccessControl[F, S],
    completion: Option[AuthenticationCompletionConfig[F]] = None
  ) extends SessionMode[F, S] {
    require(access != null, "Missing session access control")
    require(!access.isInstanceOf[BrowserSessionAccessControl[?, ?]], "Use the coordinator's browser security bundle")
    require(completion != null && !completion.contains(null), "Missing completion configuration")
  }

  /** The coordinator owns presentation leases and their cleanup. The host closes the coordinator. */
  final case class BrowserAuth[F[_], S](bundle: BrowserSecurityBundle[F, S]) extends SessionMode[F, S] {
    require(bundle != null, "Missing browser security bundle")
  }
}
