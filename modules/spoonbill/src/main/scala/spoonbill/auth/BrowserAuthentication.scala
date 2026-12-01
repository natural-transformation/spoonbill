package spoonbill.auth

import java.time.Instant
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.annotation.tailrec
import spoonbill.core.auth.{
  BrowserAuthorityStamp,
  BrowserCapacityWarning,
  BrowserConfiguration,
  BrowserContinuation,
  BrowserOwnership,
  CeremonyId
}
import spoonbill.Qsid
import spoonbill.action.*
import spoonbill.effect.{Effect, Reporter}
import spoonbill.effect.syntax.*
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.sensitive.SensitiveAccess
import spoonbill.server.*
import spoonbill.snapshot.{ObservedSnapshotWrites, ViewSnapshotSession}
import spoonbill.state.{BoundedPresentationStore, StateStorage}
import spoonbill.web.Request

/**
 * Application functions operate on immutable ordinary presentation. Neither a
 * state field nor an opaque continuation lookup can establish authorization.
 * These functions must be pure, bounded and repeatable. In shared mode
 * `allowed` can run inside the authoritative output-admission transaction; it
 * must never perform I/O, block or mutate application state.
 */
final case class BrowserPresentation[S, P](
  fresh: () => S,
  allowed: (S, Option[P]) => Boolean,
  connected: (S, Option[P], Option[BrowserContinuation]) => S
)

/** Validates that a service still uses the exact coherent installation. */
trait BrowserSecurityInstallation[F[_], S] {
  private[spoonbill] def validate[M](config: SpoonbillServiceConfig[F, S, M]): Unit
}

/**
 * One local coordinator for a provider's fenced view ownership domain.
 * Password/factor policy and the atomic host transaction remain application
 * concerns. Construction performs no I/O or starts any background work. The
 * application owns close(), including on startup failure. The constructor's
 * reporter receives coordinator diagnostics from the first operation. Pass the
 * service's reporter here too when both should use the same destination.
 */
final class BrowserAuthentication[F[_], S, P](
  val persistence: BrowserPersistence[F, P],
  presentation: BrowserPresentation[S, P],
  val configuration: BrowserConfiguration,
  storageLimits: BoundedPresentationStore.Limits = BoundedPresentationStore.Limits(),
  clock: () => Instant = () => Instant.now(),
  sensitiveAccess: BrowserView[P] => Option[SensitiveAccess[F, S]] = (_: BrowserView[P]) =>
    Option.empty[SensitiveAccess[F, S]],
  snapshots: BrowserView[P] => Option[ViewSnapshotSession[F, S]] = (_: BrowserView[P]) =>
    Option.empty[ViewSnapshotSession[F, S]],
  samePrincipal: (P, P) => Boolean = (left: P, right: P) => left == right,
  onCapacityWarning: BrowserCapacityWarning => Unit = (_: BrowserCapacityWarning) => (),
  reporter: Reporter = Reporter.PrintReporter
)(using F: Effect[F]) {
  require(configuration.scope == persistence.scope, "Browser/provider scope mismatch")
  require(persistence.capabilities.atomicHostPreparation, "Provider cannot atomically prepare with the host store")
  private val shared = persistence.capabilities.ownership == BrowserOwnership.SharedViews
  private val replacementSupport = persistence match {
    case value: BrowserReplacementSupport[F, P] @unchecked => Some(value)
    case _                                                 => None
  }

  // Concurrent checks are the provider's opt-in: with it, checks take read
  // turns keyed by the browser binding; without it, every turn is exclusive.
  private val concurrency = persistence.checkConcurrency
  private val gate = new BrowserCoordinatorGate[F](
    configuration.maxPendingOperations,
    // One slot beyond the cap for maintenance, which revalidates one view at a time.
    readCapacity = concurrency.fold(1)(_.maxConcurrentChecks + 1)
  )
  private val store = new BoundedPresentationStore[F, S](storageLimits, clock)
  private final class Attached(val view: BrowserView[P]) {
    var lease = Option.empty[store.Lease]
    private val lifecycle = new AtomicReference(BrowserViewMachine.initial)
    def ownsResource: Boolean = BrowserViewMachine.owns(lifecycle.get())
    def live: Boolean = BrowserViewMachine.live(lifecycle.get())
    def retiring: Boolean = BrowserViewMachine.retiring(lifecycle.get())
    def retainOnGuardClose: Boolean = BrowserViewMachine.retainOnGuardClose(lifecycle.get())

    @tailrec private def advance(change: BrowserViewMachine.State => BrowserViewMachine.State): Unit = {
      val before = lifecycle.get()
      val next = change(before)
      if ((next ne before) && !lifecycle.compareAndSet(before, next)) advance(change)
    }
    @tailrec private def claim(change: BrowserViewMachine.State => (BrowserViewMachine.State, Boolean)): Boolean = {
      val before = lifecycle.get()
      val (next, won) = change(before)
      if ((next eq before) || lifecycle.compareAndSet(before, next)) won else claim(change)
    }

    def prepare(reconstructed: Boolean): Unit = advance(BrowserViewMachine.prepare(_, reconstructed))
    def publish(): Unit = advance(BrowserViewMachine.publish)
    def initialized(): Unit = advance(BrowserViewMachine.initialized)
    // Read turns only claim retirement; local fencing is a later write turn.
    def markRetiring(reason: BrowserViewMachine.Retirement): Boolean = claim(BrowserViewMachine.retire(_, reason))
    def detach(reason: BrowserViewMachine.Retirement): Unit = advance(BrowserViewMachine.detach(_, reason))
    def releaseAcknowledged(): Unit = advance(BrowserViewMachine.releaseAcknowledged)
    def claimGuardClose(): Boolean = claim(BrowserViewMachine.claimGuardClose)
    def retryGuardClose(): Unit = advance(BrowserViewMachine.retryGuardClose)
  }
  // Resource indexes retain their existing traversal order and reference-identity
  // checks. The per-view machine records their membership lifecycle; neither
  // credentials nor lease handles enter that pure state.
  // Mutated only in write turns; read turns read them concurrently.
  @volatile private var attached = Map.empty[ConnectionId, Attached]
  // Claims stay owned until acknowledged cleanup, including failed setup and
  // uncertain release. The bound is enforced before dispatching provider claim.
  @volatile private var owned = Map.empty[ConnectionId, Attached]
  // Non-secret stamps live only while corresponding local presentation remains.
  private var previous = Map.empty[Qsid, (BrowserAuthorityStamp, spoonbill.core.security.ViewFence)]
  private val stopped  = new AtomicBoolean()
  private var warned = Map.empty[String, Boolean]

  private def observeCapacity(): F[Unit] = persistence.capacity.flatMap {
    case Right(Some(usage)) => F.delay {
      val warnings = usage.warnings(configuration.capacityWarningPercent)
      warnings.foreach { warning =>
        if (!warned.get(warning.resource).contains(warning.exhausted)) {
          reporter.warning(s"Browser capacity ${warning.resource}: ${warning.used}/${warning.limit}; exhausted=${warning.exhausted}")
          onCapacityWarning(warning)
        }
      }
      warned = warnings.map(value => value.resource -> value.exhausted).toMap
    }
    case Right(None) => F.unit
    case Left(_) => F.delay(reporter.warning("Browser capacity observation unavailable"))
  }.recover { case scala.util.control.NonFatal(error) => reporter.error("Browser capacity observer failed", error) }

  private def denied[A]: F[A]                                           = F.fail(new SessionAccessDenied)
  private def requireResult[A](result: Either[BrowserFailure, A]): F[A] = result.fold(_ => denied, F.pure)
  private def principal(identity: BrowserIdentity[P]): Option[P]        = identity.principal.map(_.value)
  private def tokens(request: Request.Head): Option[(BrowserBindingSecret, Option[BrowserSessionToken])] = {
    val names = Set(configuration.bindingCookieName, configuration.sessionCookieName)
    val pairs = Option(request.renderedCookie).toSeq.flatMap(_.split(';')).map(_.trim).filter(_.nonEmpty)
    val decoded =
      pairs.map(pair => scala.util.Try(java.net.URLDecoder.decode(pair.takeWhile(_ != '='), "UTF-8")).toOption)
    val duplicates = names.exists(name => decoded.count(_.contains(name)) > 1)
    val token      = request.cookie(configuration.sessionCookieName).map(BrowserSessionToken.fromString)
    // A session cookie that is no token denies the request, as before.
    if (duplicates || decoded.exists(_.isEmpty) || token.exists(_.isLeft)) None
    else
      request
        .cookie(configuration.bindingCookieName)
        .flatMap(BrowserBindingSecret.fromString(_).toOption)
        .map(_ -> token.flatMap(_.toOption))
  }
  private def capture(request: Request.Head, activate: Boolean): F[BrowserIdentity[P]] =
    tokens(request).fold(denied[BrowserIdentity[P]]) { case (binding, token) =>
      persistence.capture(binding, token, activate).flatMap(requireResult)
    }
  private def invalidate(value: Attached): F[Unit] = value.lease.fold(F.unit)(_.invalidate())
  private def reclaimLocalHistory(): F[Unit] = store.reclaimAbsentHistory().map { retained =>
    previous = previous.filter { case (qsid, _) => retained.contains(qsid) }
  }
  private[auth] def localHistoryUsage: F[(Int, Int)] = gate {
    store.resources.map(resources => resources.history -> previous.size)
  }
  private def detach(value: Attached, retain: Boolean = false,
    reason: BrowserViewMachine.Retirement = BrowserViewMachine.Retirement.Release): F[Unit] =
    if (!owned.get(value.view.connectionId).contains(value) || !value.ownsResource) F.unit
    else {
      value.detach(reason)
      if (attached.get(value.view.connectionId).contains(value)) attached -= value.view.connectionId
      // Fence local managers before waiting for SQL. If settlement fails, discard
      // retained presentation but keep the owned resource available for retry.
      val local = if (retain) value.lease.fold(F.unit)(_.release()) else invalidate(value)
      local
        .flatMap(_ => persistence.release(value.view))
        .map { _ =>
          value.releaseAcknowledged()
          if (owned.get(value.view.connectionId).contains(value)) owned -= value.view.connectionId
        }
        .recoverF { case error =>
          invalidate(value).recover { case _ => () }.flatMap(_ => F.fail(error))
        }
    }
  /**
   * One fresh observation of a view's authority inside a turn, and how a
   * denial is settled there. In a write turn a denial detaches inline, as
   * before. In a read turn it only marks the view retiring, which every later
   * turn denies on entry; the detach then runs as a write turn after the read
   * turn, scheduled by `observed`, so no turn ever waits for it.
   */
  private final class Observation(val value: Attached, read: Boolean) {
    // True once this observation marked the view retiring and so owes it a detach.
    var scheduled = false
    def fail[A](error: Throwable): F[A] =
      if (read) {
        if (value.markRetiring(BrowserViewMachine.Retirement.AuthorityDenied)) scheduled = true
        F.fail(error)
      } else detach(value, reason = BrowserViewMachine.Retirement.AuthorityDenied)
        .recover { case _ => () }.flatMap(_ => F.fail(error))
    def deny[A]: F[A] = fail(new SessionAccessDenied)
    def authority: F[BrowserIdentity[P]] =
      persistence.authorize(value.view).recoverF { case error => fail(error) }.flatMap {
        case Right(identity) if value.view.identity.sameAuthority(identity) => F.pure(identity)
        case _                                                              => deny
      }
  }
  private def check(value: Attached): F[BrowserIdentity[P]] = new Observation(value, read = false).authority
  private def withView[A](id: ConnectionId)(run: Attached => F[A]): F[A] = gate {
    attached.get(id) match {
      case Some(value) if value.live => run(value)
      case _                                    => denied
    }
  }

  /**
   * A check of an attached view: a read turn keyed by its binding when the
   * provider allows concurrent checks, otherwise an exclusive turn as before.
   * After a read turn that marked the view retiring, the detach runs as a
   * write turn before the outcome is returned; a detach the gate rejects is
   * left to the next maintenance sweep, which detaches every retiring view.
   */
  private def observed[A](id: ConnectionId)(run: Observation => F[A]): F[A] =
    if (concurrency.isEmpty) withView(id)(value => run(new Observation(value, read = false)))
    else
      attached.get(id) match {
        case None => denied
        case Some(value) =>
          val observation = new Observation(value, read = true)
          val turn = gate.read(value.view.identity.binding.digest) {
            attached.get(id) match {
              case Some(current) if (current eq value) && value.live => run(observation)
              case _                                                             => denied
            }
          }
          // One mask over the read turn and its settlement: a cancellation
          // requested during the check cannot skip the detach the view is owed.
          F.uncancelable {
            turn.map(result => Right(result): Either[Throwable, A]).recover { case error => Left(error) }.flatMap {
              result =>
                val settled = if (observation.scheduled) gate(detach(value)).recover { case _ => () } else F.unit
                settled.flatMap(_ => result.fold(F.fail, F.pure))
            }
          }
      }

  /**
   * A turn for a check with no attachment, such as an HTTP check keyed by the
   * binding cookie. The key is the binding's digest: separate parses of one
   * cookie share it, and the gate never holds the secret itself.
   */
  private def checkTurn[A](binding: BrowserBindingSecret)(operation: => F[A]): F[A] =
    if (concurrency.isEmpty) gate(operation) else gate.read(binding.digest)(operation)

  val authority: SessionAuthority[F, P] = new SessionAuthority[F, P] {
    override private[spoonbill] val replacement = replacementSupport.map {
      _ => (binding: InvocationBinding, handoff: CommittedReplacement) =>
        gate {
          F.delay {
            val valid = attached.get(binding.connectionId).exists { actual =>
              actual.live && (handoff.issuer eq actual.view.issuer) &&
              (handoff.invocationKey eq binding.replacementIdentity) &&
              handoff.connectionId == binding.connectionId && handoff.fence == actual.view.fence &&
              handoff.authority == actual.view.identity.authorityStamp && clock().isBefore(handoff.expiresAt)
            }
            if (valid) AccessDecision.Allowed else AccessDecision.Denied(AccessDenied.StaleAuthority)
          }
        }
    }
    def resolve(binding: InvocationBinding): F[Either[AccessDenied, P]] =
      observed(binding.connectionId)(_.authority)
        .map(identity => principal(identity).toRight(AccessDenied.Unauthenticated))
        .recover { case _: SessionAccessDenied => Left(AccessDenied.StaleAuthority) }
    def revalidate(binding: InvocationBinding, captured: P): F[AccessDecision] = resolve(binding).map {
      case Right(current) if samePrincipal(current, captured) => AccessDecision.Allowed
      case _                                                  => AccessDecision.Denied(AccessDenied.StaleAuthority)
    }
  }

  private val access: SessionAccessControl[F, S] = new SessionAccessControl[F, S] {
    override private[spoonbill] def securityInstallation: Option[BrowserSecurityInstallation[F, S]] = Some(installation)
    def authorizeHttp(request: Request.Head, state: S): F[Unit] = tokens(request) match {
      case None => denied
      case Some((binding, token)) =>
        checkTurn(binding) {
          persistence.inspectPrincipal(binding, token).flatMap(requireResult).flatMap { current =>
            if (presentation.allowed(state, current)) F.unit else denied
          }
        }
    }
    override def prepareHttp(qsid: Qsid, request: Request.Head, state: S): Option[F[Unit]] =
      Option.when(shared)(gate {
        tokens(request)
          .fold(denied[Option[P]]) { case (binding, token) =>
            persistence.inspectPrincipal(binding, token).flatMap(requireResult)
          }
          .flatMap { observed =>
            if (!presentation.allowed(state, observed)) denied
            else
              capture(request, activate = false).flatMap { identity =>
                if (!presentation.allowed(state, principal(identity))) denied
                else persistence.registerView(identity, qsid).flatMap(requireResult).flatMap(_ => observeCapacity())
              }
          }
      })
    def open(qsid: Qsid, request: Request.Head, owner: ConnectionId): F[SessionGuard[F, S]] =
      acquire(qsid, request, owner, existingOnly = false)
    override def resume(qsid: Qsid, request: Request.Head, owner: ConnectionId): Option[F[SessionGuard[F, S]]] =
      Some(acquire(qsid, request, owner, existingOnly = true))
  }

  private def acquire(
    qsid: Qsid,
    request: Request.Head,
    owner: ConnectionId,
    existingOnly: Boolean
  ): F[SessionGuard[F, S]] = gate {
    val origins = request.headers.collect { case (name, value) if name.equalsIgnoreCase("Origin") => value }
    if (origins.size != 1 || !configuration.allowedOrigins.contains(origins.head)) denied
    else if (!BrowserViewMachine.canClaim(owned.contains(owner), owned.size, storageLimits.active, storageLimits.pending))
      denied
    else
      reclaimLocalHistory().flatMap(_ => capture(request, activate = true)).flatMap { identity =>
        persistence.claim(identity, qsid, owner, existingOnly).flatMap(requireResult).flatMap { view =>
          val value = new Attached(view)
          owned += owner -> value
          val old     = attached.values.find(_.view.qsid == qsid)
          val prior   = previous.get(qsid)
          val changed = prior.exists(_._1 != identity.authorityStamp)
          // A denied predecessor whose deferred detach has not run yet must not
          // hand its presentation to the successor: discard it like a changed identity.
          val discard = changed || old.exists(_.retiring)
          // Same-identity takeover transfers the node map directly in claim; it
          // must not round-trip through the independently bounded disconnect cache.
          val retire = if (discard) old.fold(F.unit)(previous => detach(previous)) else F.unit
          val prepare = retire.flatMap { _ =>
            if (discard) prior.fold(F.unit)(value => store.invalidate(qsid, value._2)) else F.unit
          }.flatMap(_ => store.storage.exists(qsid.deviceId, qsid.sessionId)).flatMap { exists =>
            if (!exists || discard) {
              // A changed identity cannot inherit any previous presentation nodes.
              if (exists) denied[Boolean]
              else
                F.delay(presentation.fresh())
                  .flatMap(state => store.bootstrap(qsid, state, resetBrowser = true).map(_ => true))
            } else F.pure(false)
          }
          prepare
            .flatMap(reconstructed => store.claim(qsid, view.fence).map(lease => (reconstructed, lease)))
            .flatMap { case (reconstructed, lease) =>
              value.prepare(reconstructed)
              value.lease = Some(lease)
              old
                .fold(F.unit)(previous => detach(previous))
                .flatMap(_ => persistence.authorize(view))
                .flatMap(requireResult)
                .flatMap { current =>
                  if (!identity.sameAuthority(current)) denied[Unit] else lease.publish()
                }
                .map { _ =>
                  val guard = new SessionGuard[F, S] {
                    val applicationStateInitialization =
                      if (reconstructed)
                        ApplicationStateInitialization
                          .Reconstructed(() => F.delay { value.initialized(); () })
                      else ApplicationStateInitialization.Retained[F]()
                    override private[spoonbill] val replacementCompletion = replacementSupport.map {
                      provider => (handoff: CommittedReplacement, binding: InvocationBinding) =>
                        withView(owner) { actual =>
                          if (binding.connectionId != owner || !actual.live) denied[BrowserReplacementControl]
                          else
                            provider
                              .admitReplacementCompletion(
                                handoff,
                                BrowserReplacementInvocation.capture(actual.view, binding)
                              )
                              .flatMap(requireResult)
                              .map { control =>
                                actual.markRetiring(BrowserViewMachine.Retirement.ReplacementCompleted)
                                control
                              }
                        }
                    }
                    override val actionAuthority: Option[SessionAuthority[F, ?]] = Some(authority)
                    override val sensitive: Option[SensitiveAccess[F, S]] = sensitiveAccess(view).map { policy =>
                      new SensitiveAccess[F, S] {
                        def authorize(purpose: spoonbill.core.sensitive.Purpose, state: S): F[spoonbill.core.sensitive.Audience] =
                          withView(owner)(value => check(value).flatMap(_ => policy.authorize(purpose, state)))
                      }
                    }
                    override val viewSnapshots: Option[ViewSnapshotSession[F, S]] = snapshots(view)
                    // Decided before any write: the provider's guarded write observation
                    // paired with a session that skips unchanged projections. A missing
                    // capability or a wrapped session keeps authorizeEach and commit.
                    override private[spoonbill] val observedRootWrite: Option[ObservedRootWrite[F, S]] =
                      for {
                        observations <- persistence.guardedWriteObservations
                        session <- viewSnapshots.collect { case paired: ObservedSnapshotWrites[F, S] @unchecked => paired }
                      } yield new ObservedRootWrite[F, S] {
                        // The same turn, live check, authority comparison, denial handling and
                        // presentation checks as authorizeEach, for both presentations.
                        def observe(current: S, candidate: S): F[SnapshotRevisionReceipt] = observed(owner) { observation =>
                          val actual = observation.value
                          observations.observeWrite(actual.view).recoverF { case error => observation.fail(error) }.flatMap {
                            case Right(result) if actual.view.identity.sameAuthority(result.identity) =>
                              val who = principal(result.identity)
                              if (presentation.allowed(current, who) && presentation.allowed(candidate, who))
                                F.pure(result.receipt)
                              else observation.deny
                            case _ => observation.deny
                          }
                        }
                        def commit(receipt: SnapshotRevisionReceipt, candidate: S): F[Unit] =
                          session.commitObserved(receipt, candidate)
                      }
                    override val ownershipEpoch: Option[spoonbill.core.security.Versions.ViewOwnershipEpoch] =
                      Option.when(shared || lease.resetBrowser)(view.fence.epoch)
                    override val outputAdmission: Option[SessionOutputAdmission[F, S]] =
                      Option.when(shared)(new SessionOutputAdmission[F, S] {
                        def apply[A](output: A, produced: S, current: S): F[A] = observed(owner) { observation =>
                          val actual = observation.value
                          persistence
                            .admitOutputIf(actual.view, output) { identity =>
                              val who = principal(identity)
                              actual.view.identity.sameAuthority(identity) &&
                              presentation.allowed(produced, who) && presentation.allowed(current, who)
                            }
                            .flatMap(requireResult)
                            .recoverF { case error => observation.fail(error) }
                        }
                      })
                    def authorize(state: S): F[Unit] = observed(owner) { observation =>
                      observation.authority.flatMap { fresh =>
                        if (presentation.allowed(state, principal(fresh))) F.unit else observation.deny
                      }
                    }
                    // One fresh provider observation admits every presentation.
                    // A disallowed one detaches the view exactly like authorize.
                    override private[spoonbill] def authorizeEach(states: List[S])(using Effect[F]): F[Unit] =
                      observed(owner) { observation =>
                        observation.authority.flatMap { fresh =>
                          val who = principal(fresh)
                          if (states.forall(state => presentation.allowed(state, who))) F.unit
                          else observation.deny
                        }
                      }
                    def connected(state: S): F[S] = withView(owner) { actual =>
                      check(actual).flatMap { fresh =>
                        persistence.pending(view).flatMap(requireResult).flatMap { continuation =>
                          F.delay(presentation.connected(state, principal(fresh), continuation)).flatMap { result =>
                            if (presentation.allowed(result, principal(fresh))) F.pure(result) else denied
                          }
                        }
                      }
                    }
                    def close(): F[Unit] = F.delayAsync {
                      if (!value.claimGuardClose() || stopped.get()) F.unit
                      else
                        gate.cleanup {
                          owned.get(owner) match {
                            case Some(current) if current eq value =>
                              detach(value, retain = value.retainOnGuardClose)
                            case _ => F.unit
                          }
                        }.recoverF { case error => F.delay(value.retryGuardClose()).flatMap(_ => F.fail(error)) }
                    }
                  }
                  previous += qsid  -> (identity.authorityStamp -> view.fence)
                  value.publish()
                  attached += owner -> value
                  guard
                }
                .flatMap(guard => observeCapacity().map(_ => guard))
            }
            .recoverF { case error =>
              old
                .fold(F.unit)(previous => detach(previous).recover { case _ => () })
                .flatMap(_ => detach(value).recover { case _ => () })
                .flatMap(_ => F.fail(error))
            }
        }
      }
  }

  private val completion = AuthenticationCompletionConfig[F](
    configuration.bindingCookieName,
    configuration.sessionCookieName,
    configuration.allowedOrigins,
    configuration.secureCookies,
    configuration.cookieMaxAgeSeconds,
    (id, binding) => gate(persistence.deliver(id, binding)),
    (binding, token) =>
      gate {
        persistence.logout(binding, token).flatMap(requireResult).flatMap { _ =>
          val revoked = attached.values.filter(_.view.identity.binding == binding).toVector
          revoked.foldLeft(F.unit)((done, value) => done.flatMap(_ => detach(value)))
        }
      },
    logoutRedirect = Some(configuration.logoutRedirect),
    replacement = replacementSupport.map { provider =>
      AuthenticationReplacementConfig[F](
        request => gate(provider.replacementPending(request).flatMap(requireResult)),
        request =>
          gate {
            provider.recoverReplacement(request).flatMap {
              case Right(BrowserReplacementRecovery.ActivateExistingCookie) =>
                F.pure(AuthenticationReplacementRecovery.ActivateExistingCookie)
              case Right(BrowserReplacementRecovery.NotCommitted) =>
                F.pure(AuthenticationReplacementRecovery.NotCommitted)
              case Right(BrowserReplacementRecovery.Deliver(delivery)) =>
                provider.deliverReplacement(request, delivery).map {
                  case Right(token) => AuthenticationReplacementRecovery.Deliver(token)
                  case _            => AuthenticationReplacementRecovery.Unavailable
                }
              case _ => F.pure(AuthenticationReplacementRecovery.Unavailable)
            }
          },
        (binding, token) =>
          gate {
            if (token.isEmpty) F.pure(false)
            else persistence.capture(binding, token, activate = true).map(_.exists(_.host.nonEmpty))
          }
      )
    }
  )
  private val installation = new BrowserSecurityInstallation[F, S] {
    def validate[M](config: SpoonbillServiceConfig[F, S, M]): Unit = {
      require(config.sessionAccessControl.exists(_ eq access), "Browser access control was replaced")
      require(config.authenticationCompletion.exists(_ eq completion), "Browser completion configuration was replaced")
      require(config.stateStorage eq store.storage, "Browser presentation storage was replaced")
      require(
        config.webSocketEnabled && !config.webSocketCompressionEnabled,
        "Browser authentication requires uncompressed WebSocket"
      )
    }
  }
  def configure[M](base: SpoonbillServiceConfig[F, S, M]): SpoonbillServiceConfig[F, S, M] = {
    require(
      base.sessionAccessControl.isEmpty && base.authenticationCompletion.isEmpty && base.stateStorage == null &&
        base.browserSecurityInstallation.isEmpty,
      "Browser security must be installed once as one coherent bundle"
    )
    val result = base.copy(
      sessionAccessControl = Some(access),
      authenticationCompletion = Some(completion),
      stateStorage = store.storage,
      browserSecurityInstallation = Some(installation)
    )(base.executionContext)
    installation.validate(result)
    result
  }
  def begin(context: PublicActionContext, purpose: String = "sign-in"): F[Either[BrowserFailure, BrowserCeremony]] =
    withView(context.connectionId)(value => check(value).flatMap(_ => persistence.begin(value.view, purpose))
      .flatMap(result => observeCapacity().map(_ => result))).recover {
      case _: SessionAccessDenied => Left(BrowserFailure.Denied)
    }

  /**
   * Ordinary sign-in stays supported; authenticated security changes use
   * beginReplacement.
   */
  @deprecated("Use beginReplacement for authenticated security changes; begin is for ordinary sign-in", "5.1.0")
  def begin(context: AuthenticatedActionContext[P]): F[Either[BrowserFailure, BrowserCeremony]] =
    begin(context: PublicActionContext, "sign-in")

  /**
   * Ordinary sign-in stays supported; authenticated security changes use
   * beginReplacement.
   */
  @deprecated("Use beginReplacement for authenticated security changes; begin is for ordinary sign-in", "5.1.0")
  def begin(context: AuthenticatedActionContext[P], purpose: String): F[Either[BrowserFailure, BrowserCeremony]] =
    begin(context: PublicActionContext, purpose)

  def resume(
    context: PublicActionContext,
    id: CeremonyId,
    purpose: String = "sign-in"
  ): F[Either[BrowserFailure, BrowserCeremony]] =
    withView(context.connectionId)(value =>
      check(value).flatMap(_ => persistence.resume(value.view, id, purpose))
    ).recover { case _: SessionAccessDenied => Left(BrowserFailure.Denied) }

  /**
   * Resume a replacement through resumeReplacement instead of an ordinary
   * ceremony.
   */
  @deprecated("Use resumeReplacement for authenticated security changes; resume is for ordinary sign-in", "5.1.0")
  def resume(context: AuthenticatedActionContext[P], id: CeremonyId): F[Either[BrowserFailure, BrowserCeremony]] =
    resume(context: PublicActionContext, id, "sign-in")

  /**
   * Resume a replacement through resumeReplacement instead of an ordinary
   * ceremony.
   */
  @deprecated("Use resumeReplacement for authenticated security changes; resume is for ordinary sign-in", "5.1.0")
  def resume(
    context: AuthenticatedActionContext[P],
    id: CeremonyId,
    purpose: String
  ): F[Either[BrowserFailure, BrowserCeremony]] =
    resume(context: PublicActionContext, id, purpose)

  def recover(context: PublicActionContext, id: CeremonyId): F[Either[BrowserFailure, BrowserRecovery]] =
    withView(context.connectionId)(value => check(value).flatMap(_ => persistence.recover(value.view, id))).recover {
      case _: SessionAccessDenied => Left(BrowserFailure.Denied)
    }

  /**
   * Replacement reconciliation uses the fixed recovery outcome and transport
   * boundary.
   */
  @deprecated("Use recoverReplacementOutcome for authenticated replacement; recover is for ordinary sign-in", "5.1.0")
  def recover(context: AuthenticatedActionContext[P], id: CeremonyId): F[Either[BrowserFailure, BrowserRecovery]] =
    recover(context: PublicActionContext, id)

  /**
   * Resolve a server-owned view for a host transaction. The provider must
   * reauthorize it inside that transaction; this capture is not a write permit.
   */
  def currentView(context: PublicActionContext): F[Either[BrowserFailure, BrowserView[P]]] =
    observed(context.connectionId)(observation => observation.authority.map(_ => Right(observation.value.view)))
      .recover { case _: SessionAccessDenied => Left(BrowserFailure.Denied) }

  /**
   * HTTP state loaders may derive display data from this current observation;
   * the mandatory HTTP guard still authorizes the resulting presentation.
   */
  def currentPrincipal(request: Request.Head): F[Either[BrowserFailure, Option[P]]] = tokens(request) match {
    case None                   => F.pure(Left(BrowserFailure.Denied))
    case Some((binding, token)) => checkTurn(binding)(persistence.inspectPrincipal(binding, token))
  }
  def complete(receipt: CommittedAuthentication): UiOutcome[S] = {
    require(persistence.accepts(receipt), "Completion receipt belongs to another or closed provider")
    UiOutcome.CommitAuthentication(receipt.completionId)
  }
  def beginReplacement(
    context: AuthenticatedActionContext[P],
    purpose: String
  ): F[Either[BrowserFailure, BrowserReplacementCeremony]] =
    replacementSupport.fold(F.pure[Either[BrowserFailure, BrowserReplacementCeremony]](Left(BrowserFailure.Denied))) {
      provider =>
        withView(context.connectionId)(value =>
          check(value).flatMap(_ => provider.beginReplacement(value.view, purpose))
            .flatMap(result => observeCapacity().map(_ => result))
        ).recover { case _: SessionAccessDenied => Left(BrowserFailure.Denied) }
    }
  def resumeReplacement(
    context: AuthenticatedActionContext[P],
    id: CeremonyId,
    purpose: String
  ): F[Either[BrowserFailure, BrowserReplacementCeremony]] =
    replacementSupport.fold(F.pure[Either[BrowserFailure, BrowserReplacementCeremony]](Left(BrowserFailure.Denied))) {
      provider =>
        withView(context.connectionId)(value =>
          check(value).flatMap(_ => provider.resumeReplacement(value.view, id, purpose))
        ).recover { case _: SessionAccessDenied => Left(BrowserFailure.Denied) }
    }

  /**
   * Capture the checked current invocation without marking replacement intent.
   * This association is not proof of an activated successor or permission to
   * disclose; withSuccessorCompletion must verify that inside its transaction.
   */
  def currentInvocation(
    context: AuthenticatedActionContext[P]
  ): F[Either[BrowserFailure, BrowserReplacementInvocation]] =
    if (replacementSupport.isEmpty) F.pure(Left(BrowserFailure.Denied))
    else
      withView(context.connectionId)(value =>
        check(value).map { _ =>
          Right(BrowserReplacementInvocation.capture(value.view, context.invocationBinding))
        }
      ).recover { case _: SessionAccessDenied => Left(BrowserFailure.Denied) }

  /**
   * Capture the invocation that intends to prepare a replacement and mark its
   * transport for retirement if that action's output is suppressed or fails.
   * Disclosure-only callers use currentInvocation instead.
   */
  def replacementInvocation(
    context: AuthenticatedActionContext[P]
  ): F[Either[BrowserFailure, BrowserReplacementInvocation]] =
    currentInvocation(context).map(_.map { invocation =>
      context.invocationBinding.replacementAttempted.set(true)
      invocation
    })
  def completeReplacement(handoff: CommittedReplacement): UiOutcome[S] = UiOutcome.CommitReplacement(handoff)
  def recoverReplacementOutcome(id: CeremonyId): UiOutcome[S] = {
    require(replacementSupport.nonEmpty, "Provider does not support replacement recovery")
    UiOutcome.RecoverReplacement(id)
  }
  /**
   * A sweep takes short coordinator turns, so other operations interleave with
   * it instead of waiting for all of it. The first turn detaches retiring
   * views and runs provider maintenance. Each owned view is then revalidated
   * in its own turn; a view closed or detached since that first turn is
   * skipped. A last turn reclaims absent local history and observes capacity.
   * A sweep that overlaps close ends quietly.
   */
  def maintenance(): F[Unit] =
    gate {
      val retiring = owned.valuesIterator.filter(_.retiring).toVector
      retiring
        .foldLeft(F.unit)((done, value) => done.flatMap(_ => detach(value)))
        .flatMap(_ => persistence.maintenance())
        .map(_ => owned.values.toVector)
    }
      .flatMap(views => views.foldLeft(F.unit)((done, value) => done.flatMap(_ => revalidate(value))))
      .flatMap(_ => unlessClosing(reclaimLocalHistory().flatMap(_ => observeCapacity())))

  /** One owned view's revalidation in its own turn; a failed check detaches, inline or deferred. */
  private def revalidate(value: Attached): F[Unit] =
    if (gate.isClosing) F.unit
    else {
      val id = value.view.connectionId
      def live = value.live && owned.get(id).contains(value) && attached.get(id).contains(value)
      if (concurrency.isEmpty)
        gate(if (live) check(value).map(_ => ()).recover { case _: SessionAccessDenied => () } else F.unit)
      else if (!live) F.unit
      else observed(id)(_.authority.map(_ => ())).recover { case _: SessionAccessDenied => () }
    }

  /** Skip a maintenance turn once close was requested, instead of being rejected by it. */
  private def unlessClosing(turn: => F[Unit]): F[Unit] = if (gate.isClosing) F.unit else gate(turn)
  /**
   * A snapshot of the coordinator's counters, for sizing the concurrent-check
   * cap and diagnosing overload: the read turns running and queued now, the
   * write turns queued now, and, accumulated since construction, the checks
   * that waited for their binding, the turns the queue bound rejected, and
   * the time writers spent waiting.
   */
  def coordinatorStatistics: BrowserCoordinatorStatistics = {
    val stats = gate.stats
    BrowserCoordinatorStatistics(
      runningReads = stats.runningReads,
      queuedReads = stats.queuedReads,
      queuedWrites = stats.queuedWrites,
      bindingWaits = stats.bindingWaits,
      rejections = stats.rejections,
      writerWaitNanos = stats.writerWaitNanos
    )
  }
  def close(): F[Unit] = gate.close {
    stopped.set(true)
    val active         = owned.values.toVector
    var releaseFailure = Option.empty[Throwable]
    active
      .foldLeft(F.unit)((done, value) =>
        done.flatMap(_ =>
          detach(value).recover { case error =>
            if (releaseFailure.isEmpty) releaseFailure = Some(error)
          }
        )
      )
      .flatMap(_ => persistence.close())
      .flatMap(_ => store.close())
      .flatMap { _ =>
        attached = Map.empty; owned = Map.empty; previous = Map.empty
        releaseFailure.fold(F.unit)(F.fail)
      }
      .recoverF { case error => store.close().flatMap(_ => F.fail(error)) }
  }
}

/** Counters of the browser coordinator; see `BrowserAuthentication.coordinatorStatistics`. */
final case class BrowserCoordinatorStatistics(
  runningReads: Int,
  queuedReads: Int,
  queuedWrites: Int,
  bindingWaits: Long,
  rejections: Long,
  writerWaitNanos: Long
)
