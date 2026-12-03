package spoonbill.security.jdbc

import java.sql.{Connection, SQLException}
import java.time.Instant
import java.util.concurrent.{Executors, ScheduledExecutorService, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.ExecutionContext
import scala.util.control.NonFatal
import spoonbill.core.auth.BrowserOwnership
import spoonbill.auth.*
import spoonbill.effect.{DrainGateMachine, Effect}
import spoonbill.core.security.ViewKey
import spoonbill.security.transaction.*

/** Admission lanes, transaction settlement, retry eligibility and clock-renewal lifecycle. */
private[jdbc] final class JdbcBrowserExecution[F[_], P](context: JdbcBrowserContext[F, P], existingRunner: Option[TransactionExecutor[F, Direct, Connection]])(using F: Effect[F]) {
  import context.*
  import JdbcBrowserContext.Lane
  import JdbcBrowserExecution.CheckAttempt

  val runner = existingRunner.getOrElse(new JdbcTransactionExecutor[F](source, blockingContext))
  // With concurrent checks, a daemon thread renews the clock lease ahead of
  // expiry while observations happen, so checks perform no clock I/O inside
  // their transactions in the normal case. An expired lease still falls back
  // to the caller's own renewal, so the clock source's timeouts stay required.
  // A shared clock writer has no lease to renew: each eligible check takes its own checkpoint.
  val renewalTask: Option[ScheduledExecutorService] =
    concurrentChecks.filter(_ => ownership == BrowserOwnership.ExclusiveScope).map { _ =>
      val executor = Executors.newSingleThreadScheduledExecutor { runnable =>
        val thread = new Thread(runnable, s"spoonbill-clock-renewal-$realm")
        thread.setDaemon(true)
        thread
      }
      val period = JdbcBrowserClock.RenewAheadPeriod.toMillis
      executor.scheduleWithFixedDelay(
        () =>
          try { durableClock.renewAhead(); () }
          catch { case NonFatal(_) => () },
        period,
        period,
        TimeUnit.MILLISECONDS
      )
      executor
    }

  /** True while the background clock renewal runs. */
  def renewingInBackground: Boolean = renewalTask.exists(task => !task.isShutdown)

  def finish(lane: Lane): Unit = {
    val waiters = lifecycle.synchronized {
      updateLane(lane, DrainGateMachine.finished(laneState(lane)))
      if (allDrained) {
        val result = closeWaiters; closeWaiters = Nil; result
      } else Nil
    }
    waiters.foreach(_(Right(())))
  }
  /**
   * Runs `body` inside an admitted lane, which `close()` waits to drain. The
   * lane is finished exactly when `body` settles:
   *  - The admission and the body are made in one step, so no continuation
   *    runs between them. The built-in checked Future effect runs an
   *    instrumentation hook in each continuation, and the hook may throw: one
   *    after the admission would skip the release and leave the lane entered.
   *  - The release is attached to `body` itself, in `map` and again in
   *    `recoverF`, which also sees a hook failure in that `map`. A failure in
   *    an outer continuation may end the returned effect early, but the lane
   *    stays entered until the body has settled.
   *  - `afterFinish` runs once, right after the lane is finished, and only for
   *    an admitted call. A caller that guards its own work with a claim
   *    releases it there, so the claim is never free while the lane still
   *    holds the slot.
   */
  def owned[A](
    lane: Lane = Lane.Ordinary,
    afterFinish: () => Unit = () => ()
  )(body: => F[Either[TransactionFailure, A]]): F[Either[TransactionFailure, A]] =
    F.uncancelable {
      F.delayAsync {
        val rejection = lifecycle.synchronized {
          val before = laneState(lane)
          val budget = lane match {
            case Lane.Ordinary | Lane.Cleanup => ordinaryAdmissionBudget
            case Lane.Check                  => checkAdmissionBudget
          }
          DrainGateMachine.admission(before, budget) match {
            case DrainGateMachine.Admission.Closed => Some(OperationError.ScopeClosed)
            case DrainGateMachine.Admission.AtCapacity => Some(OperationError.CapacityExceeded)
            case DrainGateMachine.Admission.Accepted =>
              updateLane(lane, DrainGateMachine.entered(before))
              None
          }
        }
        rejection match {
          case Some(error) => F.pure(Left(TransactionFailure.Rejected(error)))
          case None =>
            val released        = new AtomicBoolean()
            def release(): Unit = if (released.compareAndSet(false, true)) { finish(lane); afterFinish() }
            // A body that throws while it is built never runs: finish the lane before the failure goes on. Any
            // throwable counts, an interrupted submission (InterruptedException is not NonFatal) included.
            val started =
              try body
              catch { case error: Throwable => release(); throw error }
            F.recoverF(F.map(started) { result =>
              release(); result
            }) { case NonFatal(error) =>
              release(); F.fail(error)
            }
        }
      }
    }
  def transaction[A](body: Connection => A): F[Either[TransactionFailure, A]] = {
    val evaluated = new AtomicBoolean()
    runner.transact { connection =>
      if (!evaluated.compareAndSet(false, true)) reject(OperationError.PermitUsed)
      if (connection.getAutoCommit) reject(OperationError.TransactionRequired)
      try {
        realmLock(connection)
        // Enrollment is known only once a transaction observes the row already
        // present: an insert may still roll back with this transaction.
        if (retention.enable(connection)) enrolled.set(true)
        body(connection)
      } catch { case error: JdbcAuthException => reject(error.error) }
    }
  }
  def run[A](body: Connection => A): F[Either[BrowserFailure, A]] =
    F.map(owned()(transaction(body)))(_.left.map(failure))

  /** True when an abort's cause is a PostgreSQL deadlock (SQLSTATE 40P01). */
  def deadlock(error: Throwable): Boolean = error match {
    case sql: SQLException       => sql.getSQLState == "40P01"
    case auth: JdbcAuthException => Option(auth.getCause).exists(deadlock)
    case _                       => false
  }

  /**
   * A check's transaction. Without the concurrent-checks setting, until the
   * realm is known to be enrolled, or when the caller chose the exclusive mode
   * before opening it, it is the exclusive transaction above. Otherwise it
   * takes the realm lock in shared mode, so checks run beside each other and
   * exclude only writers, skips enrollment, and retries once after a deadlock
   * abort that the runner reports as a settled rollback of a replayable
   * attempt. An unresolved commit, any other failure, or an attempt whose host
   * callback had started is never retried.
   */
  def readTransaction[A](shared: Boolean)(body: (Connection, Option[CheckAttempt]) => A): F[Either[TransactionFailure, A]] =
    if (!shared || concurrentChecks.isEmpty || !enrolled.get()) transaction(body(_, None))
    else {
      def attempt: F[(Either[TransactionFailure, A], Boolean)] = {
        val evaluated = new AtomicBoolean()
        val aborted   = new AtomicBoolean()
        val check     = new CheckAttempt
        F.map(runner.transact { connection =>
          if (!evaluated.compareAndSet(false, true)) reject(OperationError.PermitUsed)
          if (connection.getAutoCommit) reject(OperationError.TransactionRequired)
          try { sharedRealmLock(connection); body(connection, Some(check)) }
          catch {
            case error: JdbcAuthException =>
              if (deadlock(error)) aborted.set(true)
              reject(error.error)
            case error: SQLException if deadlock(error) =>
              aborted.set(true)
              throw error
          }
        })(result => (result, aborted.get() && check.replayable))
      }
      F.flatMap(attempt) {
        case (Left(TransactionFailure.Rejected(_) | TransactionFailure.RolledBack), true) => F.map(attempt)(_._1)
        case (result, _)                                                                 => F.pure(result)
      }
    }
  def readRun[A](shared: Boolean)(body: (Connection, Option[CheckAttempt]) => A): F[Either[BrowserFailure, A]] =
    F.map(owned(if (concurrentChecks.isDefined) Lane.Check else Lane.Ordinary)(readTransaction(shared)(body)))(
      _.left.map(failure)
    )

  /** Retry only pure admission after a separately settled pressure cleanup. */
  def admission[A](body: Connection => A): F[Either[BrowserFailure, A]] =
    F.flatMap(run(body)) {
      case Left(BrowserFailure.Capacity) =>
        F.flatMap(run(connection => reap(connection, pressure = true))) {
          case Right(true) => run(body)
          case Right(false) => F.pure(Left(BrowserFailure.Capacity))
          case Left(error) => F.pure(Left(error))
        }
      case result => F.pure(result)
    }

  /**
   * Restricted bookkeeping for the publication capability: one realm-locked
   * transaction without a view authority check, in the cleanup lane for
   * maintenance claims and the ordinary lane for request-path reconciliation.
   */
  def bookkeeping[A](cleanup: Boolean)(body: (Connection, Instant) => A): F[Either[TransactionFailure, A]] =
    owned(if (cleanup) Lane.Cleanup else Lane.Ordinary)(transaction(connection => body(connection, now())))
  def close(): F[Unit] = F.uncancelable {
    renewalTask.foreach(_.shutdownNow())
    val drained = F.promise[Unit] { callback =>
      val finished = lifecycle.synchronized {
        lanes = AdmissionLanes(DrainGateMachine.close(lanes.ordinary), DrainGateMachine.close(lanes.cleanup),
          DrainGateMachine.close(lanes.checks))
        if (allDrained) true
        else { closeWaiters = callback :: closeWaiters; false }
      }
      if (finished) callback(Right(()))
    }
    F.flatMap(drained) { _ =>
      F.flatMap(F.delay(closing.compareAndSet(false, true))) {
        case false =>
          F.promise(callback => closed.future.onComplete(value => callback(value.toEither))(ExecutionContext.parasitic))
        case true =>
          F.recoverF(F.map(F.blocking {
            val retained = lifecycle.synchronized(ownedViews)
            if (retained.nonEmpty)
              JdbcTransactions
                .run[OperationError, Unit](source, OperationError.StorageFailure, OperationError.StorageFailure) {
                  connection =>
                    realmLock(connection)
                    retained.foreach { case ((id, _), value) =>
                      val key = ViewKey.parse(id).getOrElse(reject(OperationError.StorageFailure))
                      val nextEpoch = releasedEpoch(key, value.binding, value.owner, value.epoch)
                      sql(
                        connection,
                        """UPDATE spoonbill_browser_view SET owner_id=NULL,epoch=?
                  WHERE realm=? AND namespace=? AND view_id=? AND binding_hash=? AND owner_id=? AND epoch=?"""
                      ) { query =>
                        query.setLong(1, nextEpoch); query.setString(2, realm); query.setString(3, namespace)
                        query.setString(4, id); query.setBytes(5, value.binding.bytes)
                        query.setObject(6, value.owner); query.setLong(7, value.epoch); query.executeUpdate()
                      }
                    }
                    Right(())
                }
                .fold(reject, identity)
          }(blockingContext)) { _ =>
            lifecycle.synchronized { ownedViews = Map.empty }
            issuer.close(); closed.trySuccess(()); ()
          }) { case NonFatal(error) =>
            issuer.close(); closed.tryFailure(error); F.fail(error)
          }
      }
    }
  }

}

private[jdbc] object JdbcBrowserExecution {
  /**
   * One transaction attempt of a check. A deadlock abort lets the check run
   * once more only while the attempt is replayable: no host callback that may
   * write, such as the held host's accepted hook, has started in it.
   */
  final class CheckAttempt {
    private val started = new AtomicBoolean()
    def nonReplayable(): Unit = started.set(true)
    def replayable: Boolean   = !started.get()
  }
}
