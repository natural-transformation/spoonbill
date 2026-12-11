/*
 * Copyright 2017-2020 Aleksey Fomkin
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package spoonbill.server.internal.services

import spoonbill.Qsid
import spoonbill.effect.{Effect, Reporter}
import spoonbill.effect.syntax.*
import spoonbill.state.StateStorage
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.web.PathAndQuery

/**
 * Fresh-page reservations and reclamation for the storage of one service: an
 * unguarded one, or one with a custom guard that made its storage itself.
 *
 * @param keepGone
 *   how many pages whose state was removed the service remembers, the newest
 *   ones. An attach of such a page is told to reload at once.
 */
private[services] final class FreshPageRegistry[F[_]: Effect, S](
  storage: StateStorage[F, S],
  freshLifetime: Long,
  nanoTime: () => Long,
  reporter: Reporter,
  keepGone: Int = 0
) {
  private type Metadata = SessionRegistryMachine.State[Qsid, ConnectionId, PathAndQuery]
  private val registryMonitor = new Object
  // One expiry at a time. Who has this lock finds no record releasing.
  private val expiryMonitor = new Object
  private var metadata = SessionRegistryMachine.State[Qsid, ConnectionId, PathAndQuery]()
  private def updateMetadata(change: Metadata => Metadata): Unit = registryMonitor.synchronized {
    metadata = change(metadata)
  }

  /**
   * Reserve the fresh-page record before the write so an attach sees both or
   * neither. On failure or cancellation, end the reservation and drop any
   * process-local state. The write stays inside the finalizer's scope even if
   * the storage throws before returning its effect.
   */
  def store(qsid: Qsid, state: S): F[Unit] =
    Effect[F].guarantee(
      Effect[F].delay(updateMetadata(SessionRegistryMachine.storing(_, qsid)))
        .flatMap(_ => Effect[F].delayAsync(storage.create(qsid.deviceId, qsid.sessionId, state)))
        .flatMap(_ => Effect[F].delay(updateMetadata(SessionRegistryMachine.rendered(_, qsid, nanoTime()))))
    )(Effect[F].delay(endReservation(qsid))).flatMap(_ => expire())

  /**
   * A page of a custom guard takes its id: its state is written and its record
   * made, in one step that no attach, expiry or other render of the id comes
   * between, and after any removal under the id has ended. The record waits
   * from now on, or the page gets none: the host has registered it. Whatever
   * record the id had ends.
   *
   * @param write
   *   writes the state at once, in memory
   */
  def renderAtOnce(qsid: Qsid, record: Boolean)(write: => Unit): F[Unit] =
    Effect[F].delay {
      expiryMonitor.synchronized(registryMonitor.synchronized {
        write
        metadata = SessionRegistryMachine.replaced(metadata, qsid, Option.when(record)(nanoTime()))
      })
    }.flatMap(_ => expire())

  /** A render ends the records that have expired. */
  private def expire(): F[Unit] =
    // Finish every removal this sweep claimed even if the render is cancelled.
    Effect[F].uncancelable(Effect[F].delay(expiryMonitor.synchronized(expireFreshPages())))

  /** The fresh-page records that this service holds, reservations too. Only for tests. */
  private[services] def freshPageRecords: Int = registryMonitor.synchronized {
    import SessionRegistryMachine.FreshPage
    metadata.slots.values.count(_.fresh.exists(record => record != FreshPage.Gone && record != FreshPage.Held))
  }

  /**
   * The write of a render has ended. A reservation that is still there was not
   * stored: it ends, and a state that the write left in a storage local to
   * this process is dropped, since no browser has its page. A storage over a
   * repository is never asked to delete.
   */
  private def endReservation(qsid: Qsid): Unit = {
    val reserved = registryMonitor.synchronized {
      val (next, ended) = SessionRegistryMachine.storeEnded(metadata, qsid)
      metadata = next
      ended
    }
    if (reserved && storage.localToProcess)
      try storage.drop(qsid.deviceId, qsid.sessionId)
      catch {
        case scala.util.control.NonFatal(error) =>
          try reporter.error(s"Unable to drop the state of a render that was not stored $qsid", error)
          catch { case scala.util.control.NonFatal(_) => () }
      }
  }

  /**
   * A render ends at most 100 records that nothing has claimed in their
   * lifetime. It sets no timer. In a storage that is local to this process the
   * state of each such record is removed: the record is releasing meanwhile,
   * so every attach of its session is told to reload and no attach reads the
   * storage. From any other storage nothing is removed.
   */
  private def expireFreshPages(): Unit = {
    val removing = registryMonitor.synchronized {
      val (next, keys) =
        SessionRegistryMachine.expireFresh(metadata, nanoTime(), freshLifetime, 100, removes = storage.localToProcess)
      metadata = next
      keys
    }
    // Outside the monitor: a claim meanwhile finds the record releasing.
    removing.foreach { qsid =>
      // Dropped for good: an unclaimed state does not go to a for-deletion cache.
      val dropped = scala.util.Try(storage.drop(qsid.deviceId, qsid.sessionId))
      try
        dropped.failed.foreach { error =>
          // A report that throws stops nothing: it has a try of its own.
          try reporter.error(s"Unable to remove the state of an unclaimed page $qsid", error)
          catch { case scala.util.control.NonFatal(_) => () }
        }
      finally
        // Every key that was given out leaves its releasing step, released or
        // back for a later expiry. A key left releasing would refuse every
        // attach of its session for good.
        updateMetadata(metadata =>
          if (dropped.isSuccess) SessionRegistryMachine.freshReleased(metadata, qsid, keepGone)
          else SessionRegistryMachine.freshRemovalFailed(metadata, qsid)
        )
    }
  }

  /** An attach claims the fresh-page record of its session. */
  def claim(qsid: Qsid, transport: PollAdmissionMachine.Transport): SessionRegistryMachine.FreshClaim =
    registryMonitor.synchronized {
      val (next, claim) = SessionRegistryMachine.claimFresh(
        metadata,
        qsid,
        nanoTime(),
        freshLifetime,
        PollAdmissionMachine.takesExpired(transport)
      )
      metadata = next
      claim
    }

  /** A guarded attach claims the record of its session, and holds it until it ends. */
  def hold(qsid: Qsid): SessionRegistryMachine.FreshClaim =
    registryMonitor.synchronized {
      val (next, claim) = SessionRegistryMachine.holdFresh(metadata, qsid, nanoTime(), freshLifetime)
      metadata = next
      claim
    }

  /**
   * A guarded attach has ended, with the state of its page or without it. The
   * record that it holds ends, or waits again from now on: a page that keeps
   * trying keeps its state.
   */
  def release(qsid: Qsid, acquired: Boolean): Unit =
    updateMetadata(SessionRegistryMachine.freshReturned(_, qsid, nanoTime(), acquired))

}
