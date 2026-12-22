package spoonbill.state.ownership.jdbc

import org.scalatest.Outcome
import scala.util.Using
import spoonbill.state.ownership.StorageProtocol
import spoonbill.state.testkit.StorageConformance

final class PostgresStateRepositorySpec extends StorageConformance {
  // Replacement stores in one law share the physical tables and clock.
  private var database: StateDatabase = _
  override protected def withFixture(test: NoArgTest): Outcome =
    Using.resource(new StateDatabase()) { db =>
      database = db
      super.withFixture(test)
    }

  def open(limits: StorageProtocol.Limits): StorageConformance.RetiringStore = {
    val db = database
    val id = PostgresStateRepository.create(db.source, limits)
    new StorageConformance.RetiringStore {
      val first: PostgresStateRepository = PostgresStateRepository.open(db.source, id)
      val second = PostgresStateRepository.open(StateDatabase.source(db.schema), id)
      def control = first
      def at(millis: Long): Unit = db.at(millis)
    }
  }

  checkLeaseRetirement(open)
}
