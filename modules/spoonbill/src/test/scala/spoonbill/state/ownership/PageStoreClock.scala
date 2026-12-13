package spoonbill.state.ownership

import spoonbill.state.ownership.StorageProtocol.{Limits, Millis}

/** Keep the store clock independent of the view idle and setup timers. */
private[spoonbill] final class PageStoreClock(limits: Limits) {
  @volatile var now = 0L
  val store = new InMemoryStateRepository(limits, () => now)

  final class Timer extends InMemoryLease.Timer {
    private var task: () => Unit = () => ()
    def every(period: Millis)(tick: () => Unit): () => Unit = {
      task = tick
      () => task = () => ()
    }
    def fire(): Unit = task()
  }
}
