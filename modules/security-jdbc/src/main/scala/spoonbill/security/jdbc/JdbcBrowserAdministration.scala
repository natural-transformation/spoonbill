package spoonbill.security.jdbc

import java.sql.{Connection, Timestamp}
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import scala.util.Using
import scala.util.control.NonFatal
import spoonbill.core.auth.{BrowserOwnedView, BrowserOwnedViewPage, BrowserPersistenceUsage}
import spoonbill.auth.*
import spoonbill.effect.Effect
import spoonbill.core.security.Versions.ViewOwnershipEpoch
import spoonbill.core.security.ViewKey
import spoonbill.security.transaction.*

/** Explicit capacity and ownership administration; no request authorization is inferred from its metadata. */
private[jdbc] final class JdbcBrowserAdministration[F[_], P, Tx](context: JdbcBrowserContext[F, P], execution: JdbcBrowserExecution[F, P], hostTransaction: JdbcBrowserHostTransaction[Tx])(using F: Effect[F]) {
  import context.*
  import JdbcBrowserContext.Lane
  import execution.*
  private def withHostTransaction[A](connection: Connection)(body: Tx => A): A = hostTransaction(connection)(body)

  /** Check committed loss before this transaction stages any ownership changes. */
  def reconcileOwnedViews(connection: Connection): Unit = {
    // A peer can expire or retire ownership while this process remains alive.
    // Do not let its local cleanup bookkeeping become a new retained-history cap.
    val candidates = lifecycle.synchronized(ownedViews.toVector)
    if (candidates.nonEmpty) {
      // One bounded query, not a round trip for every active connection.
      val owners = connection.createArrayOf("uuid", candidates.map(_._1._2).distinct.map(_.asInstanceOf[AnyRef]).toArray)
      val current = try sql(connection,
        "SELECT view_id,owner_id,epoch FROM spoonbill_browser_view WHERE realm=? AND namespace=? AND owner_id=ANY(?)") { query =>
        scope(query); query.setArray(3, owners)
        Using.resource(query.executeQuery()) { rows =>
          val result = Set.newBuilder[(String, UUID, Long)]
          while (rows.next()) result += ((rows.getString(1), rows.getObject(2, classOf[UUID]), rows.getLong(3)))
          result.result()
        }
      } finally owners.free()
      lifecycle.synchronized {
        candidates.foreach { case (id @ (viewId, owner), value) =>
          if (!current((viewId, owner, value.epoch)) && ownedViews.get(id).contains(value)) ownedViews -= id
        }
      }
    }
  }

  /**
   * Explicit administrative observation, never part of request authorization.
   * Counts share one authoritative transaction; applications control who may
   * see them. Local in-flight resources are bounded separately by pendingJobs.
   */
  def capacity(using Effect[F]): F[Either[BrowserFailure, Option[BrowserPersistenceUsage]]] =
    F.map(owned[Option[BrowserPersistenceUsage]]() {
      // Do not acquire the realm lock for an unsampled observation. The
      // independently committed reservation also survives a failed sample.
      val reservation = F.blocking {
        try Right(retention.reserveCapacity(now()))
        catch { case error: JdbcAuthException => Left(TransactionFailure.Rejected(error.error)) }
      }(blockingContext)
      F.flatMap(reservation) {
        case Left(error)  => F.pure(Left(error))
        case Right(false) => F.pure(Right(None))
        case Right(true)  => transaction(connection => Some(usageIn(connection)))
      }
    })(_.left.map(failure))

  def usage(): F[Either[TransactionFailure, BrowserPersistenceUsage]] = owned() {
    transaction(usageIn)
  }

  def usageIn(connection: Connection): BrowserPersistenceUsage = {
      def views(active: Boolean): Long = sql(
        connection,
        "SELECT count(*) FROM spoonbill_browser_view WHERE realm=? AND namespace=?" +
          (if (active) " AND owner_id IS NOT NULL" else "")
      ) { query =>
        scope(query)
        Using.resource(query.executeQuery()) { rows =>
          rows.next(); rows.getLong(1)
        }
      }
      def maximum(table: String, namespaceColumn: String, condition: String): Long = sql(
        connection,
        s"""SELECT COALESCE(MAX(amount),0) FROM (SELECT count(*) AS amount FROM $table
        WHERE realm=? AND $namespaceColumn=? $condition GROUP BY binding_hash) AS bindings"""
      ) { query =>
        scope(query)
        Using.resource(query.executeQuery()) { rows =>
          rows.next(); rows.getLong(1)
        }
      }
      BrowserPersistenceUsage(
        count(connection, "spoonbill_browser_slot", "namespace"),
        views(active = false),
        views(active = true),
        count(connection, "spoonbill_auth_ceremony"),
        count(connection, "spoonbill_auth_material"),
        maximum("spoonbill_browser_view", "namespace", "AND owner_id IS NOT NULL"),
        maximum("spoonbill_auth_ceremony", "namespace", ""),
        limits,
        sql(connection, "SELECT count(*) FROM spoonbill_browser_slot WHERE realm=? AND namespace=? AND current_session_id IS NULL") { query =>
          scope(query); Using.resource(query.executeQuery()) { rows => rows.next(); rows.getLong(1) }
        }
      )
  }

  /**
   * Bounded administrative discovery; identifiers are lookup metadata only. A
   * page is current at its transaction boundary, not a lease for later work.
   */
  def ownedViewPage(
    after: Option[String] = None,
    limit: Int = 100
  ): F[Either[TransactionFailure, BrowserOwnedViewPage]] = owned() {
    transaction { connection =>
      if (
        limit <= 0 || limit > 1000 || after
          .exists(value => value.isEmpty || value.length > 192 || !value.forall(c => c >= ' ' && c <= '~'))
      ) reject(OperationError.InvalidDefinition)
      val found = sql(
        connection,
        """SELECT view_id,owner_id,epoch FROM spoonbill_browser_view
        WHERE realm=? AND namespace=? AND owner_id IS NOT NULL AND view_id>?
        ORDER BY view_id LIMIT ?"""
      ) { query =>
        scope(query); query.setString(3, after.getOrElse("")); query.setInt(4, limit + 1)
        Using.resource(query.executeQuery()) { rows =>
          val result = Vector.newBuilder[BrowserOwnedView]
          while (rows.next())
            result += BrowserOwnedView(
              scope,
              rows.getString(1),
              rows.getObject(2, classOf[UUID]),
              ViewOwnershipEpoch.fromLong(rows.getLong(3)).fold(_ => reject(OperationError.StorageFailure), identity)
            )
          result.result()
        }
      }
      val page = found.take(limit)
      BrowserOwnedViewPage(page, Option.when(found.size > limit)(page.last.viewId))
    }
  }

  /**
   * Privileged, explicit retirement of one observed owner. The host callback
   * must authorize the administrator using this transaction (and may audit the
   * attempt); false or a thrown rejection rolls all writes back. Target
   * metadata is never sufficient authorization. Returning false means its fence
   * was no longer current. A successful retirement retains the snapshot and
   * permanent view row while advancing the epoch when possible; at the final
   * epoch it still clears ownership. It does not reclaim history capacity.
   */
  def retireView(target: BrowserOwnedView)(authorize: Tx => Boolean): F[Either[TransactionFailure, Boolean]] =
    F.map(owned(Lane.Cleanup) {
      transaction { connection =>
        if (
          target.scope != scope || target.viewId.isEmpty || target.viewId.length > 192 ||
          !target.viewId.forall(c => c >= ' ' && c <= '~') || target.epoch.toLong <= 0
        )
          reject(OperationError.InvalidDefinition)
        if (!withHostTransaction(connection)(authorize)) reject()
        val observed = sql(
          connection,
          """SELECT view_id,binding_hash,epoch,owner_id FROM spoonbill_browser_view WHERE realm=? AND namespace=?
          AND view_id=? AND owner_id=? AND epoch=? FOR UPDATE"""
        ) { query =>
          scope(query); query.setString(3, target.viewId); query.setObject(4, target.ownerId)
          query.setLong(5, target.epoch.toLong)
          Using.resource(query.executeQuery()) { rows =>
            if (rows.next()) Some((rows.getString(1), storedBinding(rows.getBytes(2)), rows.getLong(3),
              rows.getObject(4, classOf[UUID]))) else None
          }
        }
        observed match {
          case None => false
          case Some((id, binding, currentEpoch, owner)) =>
            // Adopted low-level rows may predate canonical ViewKey IDs. Keep
            // their retirement supported without inventing a domain key.
            val nextEpoch = ViewKey.parse(id) match {
              case Some(key) => releasedEpoch(key, binding, owner, currentEpoch)
              case None     => if (currentEpoch < Long.MaxValue) currentEpoch + 1 else currentEpoch
            }
            sql(
              connection,
              """UPDATE spoonbill_browser_view SET owner_id=NULL,epoch=?,last_seen=? WHERE realm=? AND namespace=?
              AND view_id=? AND owner_id=? AND epoch=?"""
            ) { query =>
              query.setLong(1, nextEpoch); query.setTimestamp(2, Timestamp.from(now()))
              query.setString(3, realm); query.setString(4, namespace)
              query.setString(5, target.viewId); query.setObject(6, target.ownerId); query.setLong(7, currentEpoch)
              if (query.executeUpdate() != 1) reject(OperationError.StorageFailure)
              true
            }
        }
      }
    }) { result =>
      if (result == Right(true)) lifecycle.synchronized {
        val key = target.viewId -> target.ownerId
        if (ownedViews.get(key).exists(_.epoch == target.epoch.toLong)) ownedViews -= key
      }
      result
    }
  /**
   * One maintenance pass at a time; a tick that finds one running does
   * nothing. A claim that is never released turns every later tick into a
   * no-op, so:
   *  - The claim, the transaction and the release form one uncancelable
   *    region. The transaction already is (see `owned`); a cancellation
   *    observed between the claim and the release would keep the claim.
   *  - The claim and the tick that releases it are made in one step, so no
   *    continuation runs between them. The built-in checked Future effect
   *    runs an instrumentation hook in each continuation, and the hook may
   *    throw.
   *  - Once `owned` admits the tick and builds its transaction, the claim is
   *    released when that transaction settles, as the lane is. A hook
   *    failure can end the effect that `owned` returns before then; releasing
   *    the claim there would let the next tick queue a second cleanup beside
   *    the first.
   *  - A tick that is never admitted (rejected, or failed before admission)
   *    releases the claim when the effect from `owned` ends.
   *  - Each release runs in a `map` callback and again in `recoverF`, which
   *    also sees a hook failure in that `map`. It is idempotent per tick, so
   *    a second call never clears a newer tick's claim.
   */
  def maintenance(retireMaintenanceMaterial: (Connection, Instant) => Unit): F[Unit] = F.uncancelable {
    F.delayAsync {
      if (!maintaining.compareAndSet(false, true)) F.unit
      else {
        val released        = new AtomicBoolean()
        def release(): Unit = if (released.compareAndSet(false, true)) maintaining.set(false)
        // Set when `owned` admits the tick and builds its transaction; from then on the transaction releases.
        val admitted                     = new AtomicBoolean()
        def releaseUnlessAdmitted(): Unit = if (!admitted.get()) release()
        def cleanup = {
          admitted.set(true)
          val settled =
            try transaction { connection =>
              reconcileOwnedViews(connection)
              retireMaintenanceMaterial(connection, now())
              reap(connection)
            }
            catch { case error: Throwable => release(); throw error }
          F.recoverF(F.map(settled) { result => release(); result }) { case NonFatal(error) => release(); F.fail(error) }
        }
        F.recoverF(F.map(owned(Lane.Cleanup)(cleanup)) { result =>
          releaseUnlessAdmitted()
          result match {
            case Right(_) | Left(TransactionFailure.Rejected(OperationError.ScopeClosed)) => ()
            case Left(_)                                                                  => reject(OperationError.StorageFailure)
          }
        }) { case NonFatal(error) => releaseUnlessAdmitted(); F.fail(error) }
      }
    }
  }

}
