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

package spoonbill.state

import java.io.{File, FileInputStream}
import java.nio.file.Files
import java.util
import spoonbill.core.security.{DeviceId, SessionId, ViewKey}
import spoonbill.effect.Effect
import spoonbill.internal.DevMode
import avocet.Id
import scala.collection.concurrent.TrieMap

// Internal key-only fixtures. Applications use server.PageStorage, which
// checks the exact render and owner on every operation.
private[spoonbill] abstract class StateStorage[F[_]: Effect, S] extends PresentationStore[F, S] {

  /**
   * Marks a session for removal. Implementations must tolerate retries: a
   * guarded session retries a failed removal before restoring the same view.
   * Retrying a mark that already took effect must be safe.
   */
  def remove(deviceId: DeviceId, sessionId: SessionId): Unit

  /**
   * Whether this storage is local to this process: no other process can hold a
   * view over one of its states, and `remove` has done its work when it
   * returns. Only such a storage loses the state of a page that nothing has
   * claimed. A storage that an application writes is not local,
   * and a storage over a repository is not either: its `remove` returns when the
   * deletion has only started, and another server can hold the view.
   */
  private[spoonbill] def localToProcess: Boolean = false

  /**
   * Ends the state of a page that nothing claimed, for good. Only the framework
   * calls it, at the expiry of a fresh-page record and only for a storage that
   * is local to this process. By default it is `remove`. The default storage
   * does not keep such a state in its for-deletion cache, which belongs to the
   * states of views that retired: unclaimed pages would push those out.
   * (Decided by the user on 2026-11-22, after the review of PR 42.)
   */
  private[spoonbill] def drop(deviceId: DeviceId, sessionId: SessionId): Unit = remove(deviceId, sessionId)

  /**
   * Drops this process's copy of a state that reads as no state, and nothing
   * stored. The attach that read it through `manager` calls it, while it holds
   * the entry of the session in the table of views, so no other attach of the
   * session reads it meanwhile. By default nothing is dropped: a storage that
   * an application writes keeps what it caches.
   */
  private[spoonbill] def evict(deviceId: DeviceId, sessionId: SessionId, manager: StateManager[F]): Unit = ()
}

private[spoonbill] object StateStorage {

  private[spoonbill] class DefaultStateStorage[F[_]: Effect, S: StateSerializer](
    forDeletionCacheCapacity: Int, allowDevMode: Boolean = true)
      extends StateStorage[F, S] {

    private def usesDevMode: Boolean = allowDevMode && DevMode.isActive

    // The states are in the memory of this process, and `remove` moves a state
    // into the for-deletion cache before it returns.
    override private[spoonbill] def localToProcess: Boolean = true

    private val cache = TrieMap.empty[String, StateManager[F]]
    private val forDeletionCache = {
      new util.LinkedHashMap[String, StateManager[F]](forDeletionCacheCapacity, 0.7f, true) {
        override def removeEldestEntry(entry: java.util.Map.Entry[String, StateManager[F]]): Boolean =
          this.size() > forDeletionCacheCapacity
      }
    }

    def mkKey(deviceId: DeviceId, sessionId: SessionId): String =
      ViewKey(deviceId, sessionId).value

    // The session's directory in development mode, named by a digest of the key.
    private def sessionDirectory(deviceId: DeviceId, sessionId: SessionId): File =
      new File(DevMode.sessionsDirectory, DevMode.fileName(ViewKey(deviceId, sessionId)))

    def exists(deviceId: DeviceId, sessionId: SessionId): F[Boolean] = {
      val key = mkKey(deviceId, sessionId)
      if (usesDevMode) {
        val file   = sessionDirectory(deviceId, sessionId)
        val result = cache.contains(key) || forDeletionCache.containsKey(key) || file.exists()
        Effect[F].delay(result)
      } else {
        val result = cache.contains(key) || forDeletionCache.containsKey(key)
        Effect[F].delay(result)
      }
    }

    def get(deviceId: DeviceId, sessionId: SessionId): F[StateManager[F]] =
      Effect[F].delay(getAtOnce(deviceId, sessionId))

    // A guarded attach records cleanup in the same step as promotion. Never
    // yield between taking a retired manager and installing it in the live cache.
    private[spoonbill] def getAtOnce(deviceId: DeviceId, sessionId: SessionId): StateManager[F] = {
      val key = mkKey(deviceId, sessionId)
      cache.getOrElse(key, {
        val manager = Option(forDeletionCache.synchronized(forDeletionCache.remove(key))).getOrElse {
          val directory = Option.when(usesDevMode)(sessionDirectory(deviceId, sessionId)).filter(_.exists())
          directory.map(new DevModeStateManager[F](_)).getOrElse {
            throw new NoSuchElementException(s"There is no state for ${deviceId.value}/${sessionId.value}")
          }
        }
        cache.put(key, manager)
        manager
      })
    }

    def create(deviceId: DeviceId, sessionId: SessionId, state: S): F[StateManager[F]] = {
      val key = mkKey(deviceId, sessionId)
      if (usesDevMode) {
        val directory = sessionDirectory(deviceId, sessionId)
        val sm        = new DevModeStateManager[F](directory)
        cache.put(key, sm)
        if (directory.exists()) Effect[F].delay(sm) // Do not rewrite state manager cache
        else Effect[F].map(sm.write(Id.TopLevel, state))(_ => sm)
      } else {
        val sm = new SimpleInMemoryStateManager[F]()
        cache.put(key, sm)
        Effect[F].map(sm.write(Id.TopLevel, state))(_ => sm)
      }
    }

    override def remove(deviceId: DeviceId, sessionId: SessionId): Unit = {
      val key = mkKey(deviceId, sessionId)
      cache.remove(key) foreach { sm =>
        forDeletionCache.synchronized {
          forDeletionCache.put(key, sm)
        }
      }
    }

    /**
     * Stores a state in memory at once, without an effect, as `create` does
     * outside development mode. Only the service that made this storage for a
     * custom guard calls it, in the step in which it also makes the record of
     * the page. That storage never uses development mode.
     */
    private[spoonbill] def putAtOnce(deviceId: DeviceId, sessionId: SessionId, state: S): Unit = {
      val sm = new SimpleInMemoryStateManager[F]()
      sm.cache.put(Id.TopLevel, state)
      cache.put(mkKey(deviceId, sessionId), sm)
      ()
    }

    // Past the for-deletion cache. In development mode the files stay, as after `remove`.
    override private[spoonbill] def drop(deviceId: DeviceId, sessionId: SessionId): Unit = {
      val key = mkKey(deviceId, sessionId)
      cache.remove(key)
      forDeletionCache.synchronized(forDeletionCache.remove(key))
      ()
    }
  }

  private final class DevModeStateManager[F[_]: Effect](directory: File) extends StateManager[F] {

    def getStateFile(node: Id): File =
      new File(directory, node.mkString)

    def getStateFileOpt(node: Id): Option[File] = {
      val file = getStateFile(node)
      if (file.exists()) Some(file) else None
    }

    def snapshot: F[StateManager.Snapshot] = Effect[F].delay {
      new StateManager.Snapshot {

        if (!directory.exists())
          directory.mkdirs()

        val cache: Map[Id, Array[Byte]] = directory
          .listFiles()
          .map(file => Id(file.getName) -> readFile(file))
          .toMap

        def apply[T: StateDeserializer](nodeId: Id): Option[T] =
          cache.get(nodeId) flatMap { data =>
            implicitly[StateDeserializer[T]].deserialize(data)
          }
      }
    }

    def read[T: StateDeserializer](nodeId: Id): F[Option[T]] = Effect[F].delay {
      getStateFileOpt(nodeId).flatMap { file =>
        val data = readFile(file)
        implicitly[StateDeserializer[T]].deserialize(data)
      }
    }

    def delete(nodeId: Id): F[Unit] = Effect[F].delay {
      val file = getStateFile(nodeId)
      file.delete()
      ()
    }

    def write[T: StateSerializer](nodeId: Id, value: T): F[Unit] = Effect[F].delay {
      // Creating the directory marks the session as saved. Opening the file truncates it.
      val data = implicitly[StateSerializer[T]].serialize(value)
      if (!directory.exists()) directory.mkdirs()
      Files.write(getStateFile(nodeId).toPath, data)
      ()
    }

    def readFile(file: File): Array[Byte] = {
      val stream = new FileInputStream(file)
      val data   = new Array[Byte](file.length().toInt)
      stream.read(data)
      data
    }
  }

  private[spoonbill] final class SimpleInMemoryStateManager[F[_]: Effect] extends StateManager[F] {

    val cache: TrieMap[Id, Any] = TrieMap.empty[Id, Any]

    val snapshot: F[StateManager.Snapshot] = Effect[F].pure {
      new StateManager.Snapshot {
        def apply[T: StateDeserializer](nodeId: Id): Option[T] = try {
          cache
            .get(nodeId)
            .asInstanceOf[Option[T]]
        } catch {
          case _: ClassCastException =>
            None
        }
      }
    }

    def read[T: StateDeserializer](nodeId: Id): F[Option[T]] =
      Effect[F].map(snapshot)(_.apply(nodeId))

    def delete(nodeId: Id): F[Unit] =
      Effect[F].delay {
        cache.remove(nodeId)
        ()
      }

    def write[T: StateSerializer](nodeId: Id, value: T): F[Unit] =
      Effect[F].delay {
        cache.put(nodeId, value)
        ()
      }
  }

  /**
   * A storage over a repository of the application, such as a table of a
   * database. `remove` starts `removeRepository` and does not wait for it. A
   * call for the same key that comes before that deletion has ended waits for
   * it: `exists` and `get`, so that no view starts over a state that is about
   * to go, and `create`, so that the deletion does not take the new state.
   *
   * The wait has no time limit. So `removeRepository` has to end, and it must
   * not end while it can still delete. It must not call this storage for the
   * same key: that call would wait for the deletion, and the deletion for the
   * call. After a deletion that ended with an error the calls go on with what
   * the repository holds. At most 16 calls wait for one key; a further one makes
   * the oldest of them fail.
   *
   * A deletion does not wait for a call that already runs when it starts. The
   * storage then keeps no copy in memory of what that call loads or stores, so
   * a later call asks the repository.
   *
   * A storage waits only for the deletions that it has started itself, and not
   * for those of another server or of another storage over the same repository.
   *
   * @param removeRepository
   *   deletes the state of a key
   * @param onRemoveError
   *   gets the error of a deletion that failed
   * @param key
   *   the key of a session in the repository
   */
  def fromRepository[F[_]: Effect, S: StateSerializer](
    repositoryExists: String => F[Boolean],
    loadSnapshot: String => F[Map[Id, Array[Byte]]],
    createSnapshot: (String, Map[Id, Array[Byte]]) => F[Unit],
    writeNode: (String, Id, Array[Byte]) => F[Unit],
    deleteNode: (String, Id) => F[Unit],
    removeRepository: String => F[Unit],
    onRemoveError: Throwable => Unit = _.printStackTrace(),
    key: (DeviceId, SessionId) => String = (deviceId, sessionId) => ViewKey(deviceId, sessionId).value
  ): StateStorage[F, S] =
    new StateStorage[F, S] {

      private val cache     = TrieMap.empty[String, StateManager[F]]
      private val deletions = new RepositoryDeletions[F]

      def exists(deviceId: DeviceId, sessionId: SessionId): F[Boolean] = {
        val storageKey = key(deviceId, sessionId)
        deletions.afterwards(storageKey) { _ =>
          if (cache.contains(storageKey)) Effect[F].pure(true)
          else repositoryExists(storageKey)
        }
      }

      def create(deviceId: DeviceId, sessionId: SessionId, topLevelState: S): F[StateManager[F]] = {
        val storageKey = key(deviceId, sessionId)
        val topLevelBytes = implicitly[StateSerializer[S]].serialize(topLevelState)
        val initialSnapshot = Map(Id.TopLevel -> topLevelBytes)
        deletions.afterwards(storageKey, writes = true) { turn =>
          Effect[F].map(createSnapshot(storageKey, initialSnapshot))(_ => keep(turn, initialSnapshot))
        }
      }

      def get(deviceId: DeviceId, sessionId: SessionId): F[StateManager[F]] = {
        val storageKey = key(deviceId, sessionId)
        deletions.afterwards(storageKey) { turn =>
          cache.get(storageKey) match {
            case Some(stateManager) =>
              Effect[F].pure(stateManager)
            case None =>
              Effect[F].map(loadSnapshot(storageKey))(keep(turn, _))
          }
        }
      }

      def remove(deviceId: DeviceId, sessionId: SessionId): Unit = {
        val storageKey = key(deviceId, sessionId)
        deletions.start(storageKey, onRemoveError) {
          cache.synchronized(cache.remove(storageKey))
          removeRepository(storageKey)
        }
      }

      // The manager holds the whole snapshot. A view that retires drops it
      // with the row; a state that reads as no state has no view to retire.
      override private[spoonbill] def evict(deviceId: DeviceId, sessionId: SessionId, manager: StateManager[F]): Unit = {
        cache.remove(key(deviceId, sessionId), manager)
        ()
      }

      /**
       * The manager of a state that a call has loaded or stored. It stays in
       * the cache, unless a deletion has disturbed the call. Under one lock with
       * the removal above: a deletion that starts after the question finds the
       * manager in the cache.
       *
       * A call that was cancelled counts as disturbed. On Cats Effect 2 and
       * Monix an uncancelable operation then goes on, and can store its state
       * after another call has loaded the one before. So a `create` drops what
       * is there. As in 14.0.0, the copy from before stays if that load is
       * answered later still, or if the `create` fails although it has stored.
       */
      private def keep(turn: RepositoryDeletionMachine.Turn, snapshot: Map[Id, Array[Byte]]): StateManager[F] = {
        val stateManager = repositoryStateManager(turn.key, snapshot)
        cache.synchronized {
          if (deletions.undisturbed(turn)) cache.put(turn.key, stateManager)
          else if (turn.writes) cache.remove(turn.key)
        }
        stateManager
      }

      private def repositoryStateManager(storageKey: String, initialSnapshot: Map[Id, Array[Byte]]): StateManager[F] =
        StateManager.serialized[F](
          initial = initialSnapshot,
          onWrite = Some((nodeId, bytes) => writeNode(storageKey, nodeId, bytes)),
          onDelete = Some(nodeId => deleteNode(storageKey, nodeId))
        )
    }

  def apply[F[_]: Effect, S: StateSerializer](forDeletionCacheCapacity: Int = 5000): StateStorage[F, S] =
    new DefaultStateStorage[F, S](forDeletionCacheCapacity)

  /** Transient bootstrap storage, including in development mode. Never reads or
    * writes the legacy serialized state cache; typed snapshots are independent.
    */
  def ephemeral[F[_]: Effect, S: StateSerializer](forDeletionCacheCapacity: Int = 5000): StateStorage[F, S] =
    new DefaultStateStorage[F, S](forDeletionCacheCapacity, allowDevMode = false)
}
