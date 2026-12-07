package spoonbill

import spoonbill.core.security.SessionId
import spoonbill.state.{StateManager, StateSerializer, StateStorage}
import spoonbill.state.javaSerialization.*
import spoonbill.testExecution.*
import avocet.Id
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.collection.concurrent.TrieMap
import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration.*

class StateStorageBuilderSpec extends AnyFlatSpec with Matchers {

  private def await[A](future: Future[A]): A =
    Await.result(future, 2.seconds)

  "StateManager.cached" should "store typed values and invoke write and delete hooks" in {
    val writes = TrieMap.empty[Id, Any]
    val deletes = TrieMap.empty[Id, Boolean]
    val nodeId = Id("1_2")
    val stateManager = StateManager.cached[Future](
      initial = Map(Id.TopLevel -> "initial"),
      onWrite = Some((id, value) => Future.successful(writes.put(id, value)).map(_ => ())),
      onDelete = Some(id => Future.successful(deletes.put(id, true)).map(_ => ()))
    )

    await(stateManager.read[String](Id.TopLevel)) shouldBe Some("initial")

    await(stateManager.write(nodeId, "updated"))
    await(stateManager.read[String](nodeId)) shouldBe Some("updated")
    await(stateManager.snapshot).apply[String](nodeId) shouldBe Some("updated")
    writes(nodeId) shouldBe "updated"

    await(stateManager.delete(nodeId))
    await(stateManager.read[String](nodeId)) shouldBe None
    deletes(nodeId) shouldBe true
  }

  "StateManager.serialized" should "store serialized values and invoke persistence hooks" in {
    val writes = TrieMap.empty[Id, Array[Byte]]
    val nodeId = Id("1_3")
    val stateManager = StateManager.serialized[Future](
      onWrite = Some((id, bytes) => Future.successful(writes.put(id, bytes)).map(_ => ()))
    )

    await(stateManager.write(nodeId, "stored"))

    await(stateManager.read[String](nodeId)) shouldBe Some("stored")
    implicitly[spoonbill.state.StateDeserializer[String]].deserialize(writes(nodeId)) shouldBe Some("stored")
  }

  "StateStorage.fromRepository" should "create and restore repository-backed state managers" in {
    val repository = TrieMap.empty[String, TrieMap[Id, Array[Byte]]]
    val removed = TrieMap.empty[String, Boolean]

    val storage = StateStorage.fromRepository[Future, String](
      repositoryExists = key => Future.successful(repository.contains(key)),
      loadSnapshot = key => Future.successful(repository.getOrElse(key, TrieMap.empty).toMap),
      createSnapshot = (key, snapshot) =>
        Future.successful {
          repository.put(key, TrieMap.from(snapshot.view.mapValues(_.clone()).toMap))
          ()
        },
      writeNode = (key, nodeId, bytes) =>
        Future.successful {
          repository.getOrElseUpdate(key, TrieMap.empty).put(nodeId, bytes.clone())
          ()
        },
      deleteNode = (key, nodeId) =>
        Future.successful {
          repository.getOrElseUpdate(key, TrieMap.empty).remove(nodeId)
          ()
        },
      removeRepository = key => Future.successful {
        repository.remove(key)
        removed.put(key, true)
        ()
      }
    )

    val view = Qsid.of("device", "session")
    await(storage.exists(view.deviceId, view.sessionId)) shouldBe false

    val created = await(storage.create(view.deviceId, view.sessionId, "top-level"))
    await(created.read[String](Id.TopLevel)) shouldBe Some("top-level")
    await(storage.exists(view.deviceId, view.sessionId)) shouldBe true

    val child = Id("1_4")
    await(created.write(child, "child-state"))
    await(created.delete(child))
    // The default key is the view key: the device id's length, a comma, then both ids.
    repository("6,devicesession").contains(child) shouldBe false

    val restored = await(storage.get(view.deviceId, view.sessionId))
    await(restored.read[String](Id.TopLevel)) shouldBe Some("top-level")

    storage.remove(view.deviceId, view.sessionId)
    repository.contains("6,devicesession") shouldBe false
    removed("6,devicesession") shouldBe true
  }

  it should "keep two views apart whose ids join to the same text" in {
    val repository = TrieMap.empty[String, TrieMap[Id, Array[Byte]]]
    val storage = StateStorage.fromRepository[Future, String](
      repositoryExists = key => Future.successful(repository.contains(key)),
      loadSnapshot = key => Future.successful(repository(key).toMap),
      createSnapshot = (key, snapshot) => Future.successful { repository.put(key, TrieMap.from(snapshot)); () },
      writeNode = (key, id, bytes) => Future.successful { repository(key).put(id, bytes); () },
      deleteNode = (key, id) => Future.successful { repository(key).remove(id); () },
      removeRepository = key => Future.successful { repository.remove(key); () }
    )
    // A hyphen join gives "a-b-c" for both.
    val first  = Qsid.of("a-b", "c")
    val second = Qsid.of("a", "b-c")

    await(storage.create(first.deviceId, first.sessionId, "first"))
    await(storage.exists(second.deviceId, second.sessionId)) shouldBe false
    await(storage.create(second.deviceId, second.sessionId, "second"))
    storage.remove(first.deviceId, first.sessionId)

    repository.keySet shouldBe Set("1,ab-c")
    await(storage.exists(second.deviceId, second.sessionId)) shouldBe true
  }

  "The state storages" should "refuse a missing id from a caller that bypasses the id types" in {
    // Java code can pass a missing id. A text is no id: its cast fails before any storage is asked.
    val storages = Seq(
      StateStorage[Future, String](),
      StateStorage.fromRepository[Future, String](
        repositoryExists = _ => Future.successful(false),
        loadSnapshot = _ => Future.successful(Map.empty),
        createSnapshot = (_, _) => Future.unit,
        writeNode = (_, _, _) => Future.unit,
        deleteNode = (_, _) => Future.unit,
        removeRepository = _ => Future.unit
      )
    )
    val device = Qsid.of("device", "session").deviceId
    storages.foreach { storage =>
      intercept[IllegalArgumentException](storage.exists(device, null.asInstanceOf[SessionId]))
    }
    Seq("", "..", "x" * 61).foreach { text =>
      a[ClassCastException] should be thrownBy text.asInstanceOf[SessionId]
    }
  }
}
