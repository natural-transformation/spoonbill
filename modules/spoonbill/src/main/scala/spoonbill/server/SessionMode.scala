package spoonbill.server

import spoonbill.auth.BrowserSecurityBundle
import spoonbill.state.StateStorage

/** Chooses the session authority and the owner of its presentation storage. */
sealed trait SessionMode[F[_], S] {
  private[spoonbill] final def accessControl: Option[SessionAccessControl[F, S]] = this match {
    case SessionMode.Legacy(_)                 => None
    case SessionMode.CustomGuard(access, _, _) => Some(access)
    case SessionMode.BrowserAuth(bundle)       => Some(bundle.access)
  }

  private[spoonbill] final def completionConfig: Option[AuthenticationCompletionConfig[F]] = this match {
    case SessionMode.Legacy(_)                     => None
    case SessionMode.CustomGuard(_, completion, _) => completion
    case SessionMode.BrowserAuth(bundle)           => Some(bundle.completion)
  }
}

object SessionMode {
  /** Each service allocates its own default store when storage is omitted. */
  final case class Legacy[F[_], S](storage: Option[StateStorage[F, S]] = None) extends SessionMode[F, S] {
    require(storage != null && !storage.contains(null), "Missing legacy storage")
  }

  /**
   * Each service allocates an ephemeral bootstrap store when none is supplied.
   * The service marks acquired state for removal on teardown and retries a
   * failed removal before restoring that view. The host owns external resources.
   *
   * A page that no attach has claimed within the idle timeout of a session
   * loses its state at a later render, and is told to reload if it connects
   * after all. This holds for the stores of `StateStorage.ephemeral` and
   * `StateStorage.apply`, which are local to the process, and for a page that
   * `SessionAccessControl.prepareHttp` did not register: the view of a
   * registered one can be on another server.
   */
  final case class CustomGuard[F[_], S](
    access: SessionAccessControl[F, S],
    completion: Option[AuthenticationCompletionConfig[F]] = None,
    bootstrapStorage: Option[StateStorage[F, S]] = None
  ) extends SessionMode[F, S] {
    require(access != null, "Missing session access control")
    require(!access.isInstanceOf[BrowserSessionAccessControl[?, ?]], "Use the coordinator's browser security bundle")
    require(completion != null && !completion.contains(null), "Missing completion configuration")
    require(bootstrapStorage != null && !bootstrapStorage.contains(null), "Missing bootstrap storage")
  }

  /** The coordinator owns presentation leases and their cleanup. The host closes the coordinator. */
  final case class BrowserAuth[F[_], S](bundle: BrowserSecurityBundle[F, S]) extends SessionMode[F, S] {
    require(bundle != null, "Missing browser security bundle")
  }
}
