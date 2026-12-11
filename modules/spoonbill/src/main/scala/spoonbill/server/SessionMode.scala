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
   * In the store that the service allocates, a page loses its state at a later
   * page render once it has waited for the idle timeout of a session, since it
   * was rendered or since an attach of it last ended without its state, as when
   * its guard refuses to open it. If it connects after that, it reloads. The service remembers the newest 5000 such pages; an older one
   * goes to `SessionAccessControl.resume`, as after a restart. A page that
   * `SessionAccessControl.prepareHttp` has registered keeps its state, since
   * its view can be on another server. So does every page in a store that is
   * supplied, since other services can use it too.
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
