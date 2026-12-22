package spoonbill.server

import spoonbill.Qsid
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.web.Request

/**
 * Mandatory security integration, separate from optional observer extensions.
 * Implementations resolve cookies/server authority themselves. Presentation
 * state describes required access; it must never manufacture a principal. open
 * must release any partially acquired resources when it fails.
 */
trait SessionAccessControl[F[_], S] {
  def authorizeHttp(request: Request.Head, state: S): F[Unit]

  /**
   * Optional durable registration of the server-generated bootstrap before the
   * HTTP response can direct its first socket to another serving node.
   * The default custom-guard bootstrap store keeps registered pages until
   * they connect here. With `PageStorage`, the shared store still enforces
   * the fresh page deadline after registration.
   */
  def prepareHttp(qsid: Qsid, request: Request.Head, state: S): Option[F[Unit]] = None
  def open(qsid: Qsid, request: Request.Head, connectionId: ConnectionId): F[SessionGuard[F, S]]

  /**
   * Opt-in restart recovery when there is no local bootstrap cache. The host
   * must validate current authority and atomically claim an existing view;
   * unknown view IDs must not allocate new ownership or snapshot rows. None
   * preserves the normal reload behavior for ephemeral views.
   */
  def resume(qsid: Qsid, request: Request.Head, connectionId: ConnectionId): Option[F[SessionGuard[F, S]]] = None
}

/** This guard operates on the presenting coordinator's own store and completion configuration. */
private[spoonbill] trait BrowserSessionAccessControl[F[_], S] extends SessionAccessControl[F, S]

/** Admission of a materialized immutable frame/chunk, not a reusable permit. */
trait SessionOutputAdmission[F[_], S] {

  /**
   * Validate both immutable presentations against the same current authority
   * that admits this output. No authorization may be cached across frames.
   */
  def apply[A](output: A, produced: S, current: S): F[A]
}

/** Local presentation adoption, independent of optional durable snapshots. */
enum ApplicationStateInitialization[F[_]] {

  /**
   * Adopt existing local presentation; snapshots retain their own restoration
   * policy.
   */
  case Retained()

  /**
   * Load the checked application route and acknowledge its authorized baseline
   * before retaining it. The callback keeps the effect lazy even with Future.
   */
  case Reconstructed(acknowledge: () => F[Unit])
}

trait SessionGuard[F[_], S] {
  def applicationStateInitialization: ApplicationStateInitialization[F]

  private[spoonbill] def replacementCompletion
    : Option[(spoonbill.auth.CommittedReplacement, spoonbill.action.InvocationBinding) => F[
      spoonbill.auth.BrowserReplacementControl
    ]] = None

  /**
   * Coordinator-installed action authority; foreign form authorities fail
   * closed.
   */
  def actionAuthority: Option[spoonbill.action.SessionAuthority[F, ?]] = None

  /** Separate, default-deny authority for transient sensitive disclosure. */
  def sensitive: Option[spoonbill.sensitive.SensitiveAccess[F, S]] = None

  /**
   * Opt-in, non-sensitive presentation persistence bound to this guard's
   * freshly resolved identity and exclusive view owner. Never derive this
   * binding from restored presentation or browser-supplied authority. Live
   * state uses a fresh in-memory manager. Any explicitly configured legacy
   * StateStorage is still used for HTTP bootstrap and must itself be transient.
   */
  def viewSnapshots: Option[spoonbill.snapshot.ViewSnapshotSession[F, S]] = None

  /**
   * Shared owners must fence every completed protected frame and download chunk
   * after materialization, immediately before transport handoff.
   */
  def outputAdmission: Option[SessionOutputAdmission[F, S]] = None

  /**
   * Rebuild the DOM on attachment even without a durable projection, for
   * example when restoring a server-side authentication challenge.
   */
  def ownershipEpoch: Option[spoonbill.core.security.Versions.ViewOwnershipEpoch] = None

  /**
   * Revalidate current session/ownership/policy; never await browser RPC here.
   */
  def authorize(state: S): F[Unit]

  /**
   * Authorize every presentation against one fresh authority observation, for
   * example the current and the produced presentation of one frame. Nothing is
   * cached between calls. The default makes one `authorize` call per state, in
   * order; the coordinator's guard makes a single provider observation.
   */
  private[spoonbill] def authorizeEach(states: List[S])(using effect: spoonbill.effect.Effect[F]): F[Unit] =
    states.foldLeft(effect.unit)((checked, state) => effect.flatMap(checked)(_ => authorize(state)))

  /**
   * The coordinator's pairing of a provider's guarded write observation with
   * this guard's snapshot session, for the queued top-level write. None, the
   * default, keeps authorizeEach followed by the session's ordinary commit.
   */
  private[spoonbill] def observedRootWrite: Option[ObservedRootWrite[F, S]] = None

  /**
   * Derive connected presentation from freshly verified server authority.
   * Called after rebuilding the existing DOM baseline and before user events.
   */
  def connected(state: S): F[S]
  def close(): F[Unit]
}

/**
 * The queued top-level write of a guard whose snapshot session skips unchanged
 * projections. observe is one fresh authority observation that admits both the
 * current and the candidate presentation, as authorizeEach does, and returns
 * the observation's one-use receipt. commit hands that receipt and the
 * candidate to the paired snapshot session. Both run inside one queued write,
 * and the in-memory root is published only after both succeed.
 */
private[spoonbill] trait ObservedRootWrite[F[_], S] {
  def observe(current: S, candidate: S): F[spoonbill.auth.SnapshotRevisionReceipt]
  def commit(receipt: spoonbill.auth.SnapshotRevisionReceipt, candidate: S): F[Unit]
}

final class SessionAccessDenied extends SecurityException("Session access denied")
