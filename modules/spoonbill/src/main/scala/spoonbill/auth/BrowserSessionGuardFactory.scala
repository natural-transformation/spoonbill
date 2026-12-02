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
import spoonbill.state.{BoundedPresentationStore, PresentationStore}
import spoonbill.web.Request

private[auth] object BrowserSessionGuardFactory {
  trait Attachment[P] {
    def view: BrowserView[P]
    def live: Boolean
    def initialized(): Unit
    def markRetiring(reason: BrowserViewMachine.Retirement): Boolean
  }
  trait Observation[F[_], P, A <: Attachment[P]] {
    def value: A
    def authority: F[BrowserIdentity[P]]
    def fail[B](error: Throwable): F[B]
    def deny[B]: F[B]
  }
  /** Existing coordinator turns and settlement, with no mutable indexes or lease store exposed. */
  trait Coordinator[F[_], P, A <: Attachment[P], O <: Observation[F, P, A]] {
    def withView[B](id: ConnectionId)(run: A => F[B]): F[B]
    def observed[B](id: ConnectionId)(run: O => F[B]): F[B]
    def check(value: A): F[BrowserIdentity[P]]
    def closeGuard(value: A, owner: ConnectionId): F[Unit]
    def requireResult[B](result: Either[BrowserFailure, B], operation: String): F[B]
    def onProviderRefusal[B](operation: String, failure: BrowserFailure)(fallback: => F[B]): F[B]
  }
}

/** Builds concrete guards while the coordinator continues to own all attachment and turn state. */
private[auth] final class BrowserSessionGuardFactory[F[_], S, P,
  A <: BrowserSessionGuardFactory.Attachment[P], O <: BrowserSessionGuardFactory.Observation[F, P, A]](
  coordinator: BrowserSessionGuardFactory.Coordinator[F, P, A, O],
  persistence: BrowserPersistence[F, P],
  presentation: BrowserPresentation[S, P],
  shared: Boolean,
  replacementSupport: Option[BrowserReplacementCapability[F, P]],
  authority: SessionAuthority[F, P],
  sensitiveAccess: BrowserView[P] => Option[SensitiveAccess[F, S]],
  snapshots: BrowserView[P] => Option[ViewSnapshotSession[F, S]]
)(using F: Effect[F]) {
  import coordinator.*
  private def denied[B]: F[B] = F.fail(new SessionAccessDenied)
  private def principal(identity: BrowserIdentity[P]): Option[P] = identity.principal.map(_.value)

  def create(value: A, view: BrowserView[P], owner: ConnectionId, reconstructed: Boolean, resetBrowser: Boolean): SessionGuard[F, S] =
    new SessionGuard[F, S] {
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
                .flatMap(requireResult(_, "admitReplacementCompletion"))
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
              case Right(_) => observation.deny
              case Left(failure) =>
                onProviderRefusal("observeWrite", failure)(observation.deny[SnapshotRevisionReceipt])
            }
          }
          def commit(receipt: SnapshotRevisionReceipt, candidate: S): F[Unit] =
            session.commitObserved(receipt, candidate)
        }
      override val ownershipEpoch: Option[spoonbill.core.security.Versions.ViewOwnershipEpoch] =
        Option.when(shared || resetBrowser)(view.fence.epoch)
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
              .flatMap(requireResult(_, "admitOutputIf"))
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
          persistence.pending(view).flatMap(requireResult(_, "pending")).flatMap { continuation =>
            F.delay(presentation.connected(state, principal(fresh), continuation)).flatMap { result =>
              if (presentation.allowed(result, principal(fresh))) F.pure(result) else denied
            }
          }
        }
      }
      def close(): F[Unit] = coordinator.closeGuard(value, owner)
  }
}
