package spoonbill.effect
package scoped

import StreamRoutingMachine.{Lane, Pull, Reader}

/** One publication and the next demand from each active subscriber.
  * Each timed round starts from the same immutable snapshot. The stalled
  * case ends with no credit, so it cannot publish another value.
  */
object HubCost {
  import HubMachine.{credit, initial, step}
  import HubMachine.Event.*

  private final class Round(width: Int, stalled: Boolean) {
    require(width >= 2)
    private val attached = (1 to width).foldLeft(initial[Int](Capacity.from(1).get)) { (state, _) =>
      step(state, Attach(new Lane)).state
    }

    // The original full-buffer scan short-circuits. Put the idle subscriber
    // halfway through its traversal instead of relying on identity hashes.
    private val order = attached.routing.lanes.keysIterator.toArray
    private val active = order.indices.collect {
      case i if !stalled || i != width / 2 => (order(i), new Pull)
    }.toArray

    // Subscribers can attach before the producer starts. A first demand
    // earns credit, then the others arrive during that same upstream read.
    private val before = {
      val (first, ticket) = active.head
      val (reading, grant) = credit(step(attached, Read(first, ticket)).state)
      require(grant.contains(true))
      active.tail.foldLeft(reading) { case (s, (lane, pull)) => step(s, Read(lane, pull)).state }
    }

    def time(rounds: Int): Double = {
      var delivered = 0L
      var checks = 0L
      var state = before
      // Like Shared.wake, ask again only while the producer is parked.
      def wake(): Unit = if (state.routing.reader == Reader.Waiting) {
        state = credit(state)._1
        checks += 1
      }

      val start = System.nanoTime()
      var round = 0
      while (round < rounds) {
        val published = step(before, Value(42))
        delivered += published.deliveries.size
        state = published.state
        wake()
        var i = 0
        while (i < active.length) {
          val (lane, ticket) = active(i)
          state = step(state, Exited(lane, ticket, None)).state
          wake()
          state = step(state, Read(lane, new Pull)).state
          wake()
          i += 1
        }
        round += 1
      }
      val elapsed = System.nanoTime() - start
      require(delivered == rounds.toLong * active.length && state.inFlight.size == active.length)
      require(checks == rounds.toLong * (if (stalled) 1 + 2 * active.length else 3))
      require(state.routing.reader == (if (stalled) Reader.Waiting else Reader.Reading))
      require(state.routing.lanes(order(width / 2)).values.size == (if (stalled) 1 else 0))
      elapsed.toDouble / rounds
    }

    def measure(): Unit = {
      val warm = time(1)
      val rounds = (15000000.0 / warm).toInt.max(1).min(1000)
      val median = Vector.fill(5)(time(rounds)).sorted.apply(2)
      val label = if (stalled) "one-stalled" else "all-fast"
      println(f"$label%-11s $width%6d ${active.length}%10d $rounds%6d ${median / 1000}%12.1f ${median / active.length}%12.1f")
    }
  }

  def main(args: Array[String]): Unit = {
    val widths = if (args.isEmpty) Array(100, 300, 1000, 3000, 10000) else args.map(_.toInt)
    val cases = List(false, true)
    for (stalled <- cases) new Round(100, stalled).time(300)
    println("case         lanes deliveries rounds    us/round  ns/delivery")
    for (stalled <- cases; width <- widths) new Round(width, stalled).measure()
  }
}
