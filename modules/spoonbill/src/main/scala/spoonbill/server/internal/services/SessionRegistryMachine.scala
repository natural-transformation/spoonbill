package spoonbill.server.internal.services

import scala.collection.immutable.TreeMap

/**
 * Metadata only. Application handles and their asynchronous publication stay in
 * the application table. Storage retirement executes outside the metadata
 * monitor, while the exact attachment owner retains the local fence.
 *
 * An unguarded page has a fresh-page record: reserved while its state is
 * stored, made when the state is stored, and taken once by the attach of its
 * session. A write that fails or is cancelled ends the reservation.
 * The record is positive evidence that the stored state is the one that the
 * page shows. A record ends in one of three steps of this one state, so only
 * one can win: a claim takes it, or an expiry takes it at a later render, or
 * the removal of its state ends it. A claimed record cannot expire, and a
 * record whose state is being removed refuses every claim.
 *
 * A page of a custom guard has a record too, if the service made its storage
 * itself. Its render stores the state and makes the record in one step. Its
 * attach does not take the record but holds it, until it ends: with the state,
 * and then the record ends, or without, and then the record waits again. A
 * guard may refuse a page now and open it a moment later. A record belongs to
 * the newest page under its id: a new render replaces it, also a held one, and
 * an attach of the page before then holds nothing.
 */
private[spoonbill] object SessionRegistryMachine {

  /** The fresh-page record of a page, with the time when the page was rendered. */
  enum FreshPage {

    /**
     * Reserved while the state of the page is stored. It is not in the order
     * of the renders, so no expiry takes it, and a claim finds no record: no
     * browser has the page yet. Added after the review at `fe313e1a`.
     */
    case Storing

    /** Rendered, and not claimed. */
    case Waiting(rendered: Long)

    /** Expired, and its state is being removed from a storage that is local to this process. */
    case Releasing(rendered: Long)

    /** A guarded attach holds it: no expiry takes it, and no other claim finds it. */
    case Held

    /**
     * Expired, and its state is removed. Only a guarded session keeps this,
     * and only for its newest such pages: a guard that can resume a page
     * without a local state might refuse this one for good, since it may never
     * have opened it. So the page is told to reload, and its guard is not asked.
     */
    case Gone
  }

  /** What a claim of the fresh-page record finds. */
  enum FreshClaim {

    /** A record within its lifetime. The claim has taken it. */
    case Fresh

    /** A record older than its lifetime. The claim took it only when it was asked to. */
    case Expired

    /** No record: this server did not render the page, or made no record of it, or an attach has it. */
    case Absent

    /** The state of this page is being removed, or it is gone. */
    case Releasing
  }

  final case class Slot[C, P](
    owner: Option[C] = None,
    retryRemoval: Boolean = false,
    bootstrap: Option[(Long, P)] = None,
    fresh: Option[FreshPage] = None
  )
  /**
   * Keys in the order in which they came, each once. A key that is removed
   * leaves nothing behind. A `VectorMap` kept a slot for every key that it had
   * ever held while it was not empty: one for each render on a server where a
   * record is always waiting (found in the review of PR 42). Two orders are
   * equal when they hold the same keys in the same order.
   */
  final class Order[K] private (bySeq: TreeMap[Long, K], seqOf: Map[K, Long], next: Long) {
    def size: Int                 = seqOf.size
    /** What the order holds: one entry for each key that it has. */
    def held: Int                 = bySeq.size
    def keys: Iterable[K]         = bySeq.values
    def keysIterator: Iterator[K] = bySeq.valuesIterator
    def headKey: K                = bySeq.head._2
    def removed(key: K): Order[K] = seqOf.get(key).fold(this)(seq => new Order(bySeq - seq, seqOf - key, next))
    /** `key` at the end; a key that is there moves to the end. */
    def last(key: K): Order[K] = {
      val (rest, restSeq) = seqOf.get(key).fold((bySeq, seqOf))(seq => (bySeq - seq, seqOf - key))
      new Order(rest.updated(next, key), restSeq.updated(key, next), next + 1L)
    }
    override def equals(other: Any): Boolean = other match {
      case that: Order[?] => keys.toVector == that.keys.toVector
      case _              => false
    }
    override def hashCode: Int    = keys.toVector.hashCode
    override def toString: String = keys.mkString("Order(", ", ", ")")
  }
  object Order {
    def empty[K]: Order[K] = new Order[K](TreeMap.empty[Long, K], Map.empty[K, Long], 0L)
  }

  final case class State[K, C, P](
    slots: Map[K, Slot[C, P]] = Map.empty[K, Slot[C, P]],
    bootstrapOrder: Order[K] = Order.empty[K],
    freshOrder: Order[K] = Order.empty[K],
    // The records that are gone, the oldest first.
    goneOrder: Order[K] = Order.empty[K]
  )
  private def slot[K, C, P](state: State[K, C, P], key: K): Slot[C, P] =
    state.slots.getOrElse(key, Slot[C, P]())
  private def put[K, C, P](state: State[K, C, P], key: K, value: Slot[C, P]): State[K, C, P] =
    state.copy(slots =
      if (value.owner.isEmpty && !value.retryRemoval && value.bootstrap.isEmpty && value.fresh.isEmpty) state.slots - key
      else state.slots.updated(key, value)
    )

  def claim[K, C, P](state: State[K, C, P], key: K, owner: C): (State[K, C, P], Boolean) = {
    val previous = slot(state, key)
    if (previous.owner.nonEmpty) (state, false)
    else (put(state, key, previous.copy(owner = Some(owner))), true)
  }
  def release[K, C, P](state: State[K, C, P], key: K, owner: C): State[K, C, P] = {
    val previous = slot(state, key)
    if (previous.owner.contains(owner)) put(state, key, previous.copy(owner = None)) else state
  }
  def needsRemoval[K, C, P](state: State[K, C, P], key: K): Boolean =
    state.slots.get(key).exists(_.retryRemoval)
  def removalFailed[K, C, P](state: State[K, C, P], key: K): State[K, C, P] =
    put(state, key, slot(state, key).copy(retryRemoval = true))
  def removalSucceeded[K, C, P](state: State[K, C, P], key: K): State[K, C, P] =
    put(state, key, slot(state, key).copy(retryRemoval = false))

  def remember[K, C, P](state: State[K, C, P], key: K, created: Long, path: P, capacity: Int): State[K, C, P] = {
    require(capacity > 0)
    val previous = slot(state, key)
    val ordered  = if (previous.bootstrap.nonEmpty) state.bootstrapOrder else state.bootstrapOrder.last(key)
    val next     = put(state.copy(bootstrapOrder = ordered), key, previous.copy(bootstrap = Some(created -> path)))
    if (ordered.size <= capacity) next else take(next, ordered.headKey)._1
  }
  def take[K, C, P](state: State[K, C, P], key: K): (State[K, C, P], Option[(Long, P)]) = {
    val previous = slot(state, key)
    if (previous.bootstrap.isEmpty) (state, None)
    else
      (
        put(state.copy(bootstrapOrder = state.bootstrapOrder.removed(key)), key, previous.copy(bootstrap = None)),
        previous.bootstrap
      )
  }
  // The original monotonic-duration test is inclusive, and retains Long wrap semantics.
  def fresh(created: Long, now: Long, retentionNanos: Long): Boolean = now - created <= retentionNanos

  /** The record of the fresh page itself, without the order of the renders. */
  private def withFresh[K, C, P](state: State[K, C, P], key: K, value: Option[FreshPage]): State[K, C, P] =
    put(state, key, slot(state, key).copy(fresh = value))
  private def withoutFresh[K, C, P](state: State[K, C, P], key: K): State[K, C, P] =
    withFresh(state.copy(freshOrder = state.freshOrder.removed(key), goneOrder = state.goneOrder.removed(key)), key, None)

  /**
   * The state of a page is being stored: its record is reserved, so that no
   * stored state is without a record, and no expiry can take the record of a
   * write that is still running. A record whose state is being removed stays
   * as it is.
   */
  def storing[K, C, P](state: State[K, C, P], key: K): State[K, C, P] =
    slot(state, key).fresh match {
      case Some(FreshPage.Releasing(_)) => state
      case _                            => withFresh(withoutFresh(state, key), key, Some(FreshPage.Storing))
    }

  /**
   * The write of a reserved record has ended without the record: it failed or
   * was cancelled. The reservation ends, and the answer says whether there was
   * one, so that a state that the write left in a local storage is dropped.
   */
  def storeEnded[K, C, P](state: State[K, C, P], key: K): (State[K, C, P], Boolean) =
    slot(state, key).fresh match {
      case Some(FreshPage.Storing) => (withFresh(state, key, None), true)
      case _                       => (state, false)
    }

  /**
   * The state of a page of the session is stored at `now`: its record waits
   * from then on, at the end of the order. A record whose state is being
   * removed stays as it is.
   */
  def rendered[K, C, P](state: State[K, C, P], key: K, now: Long): State[K, C, P] =
    slot(state, key).fresh match {
      case Some(FreshPage.Releasing(_)) => state
      case _ =>
        // A new render moves the record to the end of the order.
        val ended = withoutFresh(state, key)
        withFresh(ended.copy(freshOrder = ended.freshOrder.last(key)), key, Some(FreshPage.Waiting(now)))
    }

  /**
   * An attach claims the record of its session. A record within its
   * lifetime is taken. An expired one is taken only with `takeExpired`: a poll
   * leaves it where it is, so that the expiry can end it. The age is checked
   * here, so the answer does not depend on other renders.
   */
  def claimFresh[K, C, P](
    state: State[K, C, P],
    key: K,
    now: Long,
    lifetimeNanos: Long,
    takeExpired: Boolean
  ): (State[K, C, P], FreshClaim) =
    slot(state, key).fresh match {
      case None                         => (state, FreshClaim.Absent)
      case Some(FreshPage.Storing | FreshPage.Held)      => (state, FreshClaim.Absent)
      case Some(FreshPage.Releasing(_) | FreshPage.Gone) => (state, FreshClaim.Releasing)
      case Some(FreshPage.Waiting(rendered)) =>
        if (fresh(rendered, now, lifetimeNanos)) (withoutFresh(state, key), FreshClaim.Fresh)
        else if (takeExpired) (withoutFresh(state, key), FreshClaim.Expired)
        else (state, FreshClaim.Expired)
    }

  /**
   * A guarded attach claims the record of its session at any age, and holds
   * it. What it finds is what [[claimFresh]] finds.
   */
  def holdFresh[K, C, P](state: State[K, C, P], key: K, now: Long, lifetimeNanos: Long): (State[K, C, P], FreshClaim) =
    slot(state, key).fresh match {
      case Some(FreshPage.Waiting(rendered)) =>
        val held = withFresh(state.copy(freshOrder = state.freshOrder.removed(key)), key, Some(FreshPage.Held))
        (held, if (fresh(rendered, now, lifetimeNanos)) FreshClaim.Fresh else FreshClaim.Expired)
      case _ => claimFresh(state, key, now, lifetimeNanos, takeExpired = true)
    }

  /**
   * The attach that holds the record has ended, at `now`. If it acquired the
   * state, the record ends. If not, the state is still the one of the render,
   * and the record waits again from now on. A record that a new page has
   * replaced stays as it is.
   */
  def freshReturned[K, C, P](state: State[K, C, P], key: K, now: Long, acquired: Boolean): State[K, C, P] =
    slot(state, key).fresh match {
      case Some(FreshPage.Held) if acquired => withoutFresh(state, key)
      case Some(FreshPage.Held)             => rendered(state, key, now)
      case _                                => state
    }

  /**
   * At most `limit` records that are older than their lifetime, the oldest
   * first. With `removes` they become [[FreshPage.Releasing]], and their keys
   * are given out for the removal of their states; each key is given out once.
   * Without `removes` the records just end, and nothing is given out. No count
   * pushes a record out: only its age does.
   */
  def expireFresh[K, C, P](
    state: State[K, C, P],
    now: Long,
    lifetimeNanos: Long,
    limit: Int,
    removes: Boolean
  ): (State[K, C, P], Vector[K]) = {
    require(limit > 0)
    // The order is the order of the renders. The first record within its
    // lifetime ends the search: the ones after it are younger.
    val expired = state.freshOrder.keysIterator
      .map(key => key -> slot(state, key).fresh)
      .filterNot { case (_, record) => record.exists(_.isInstanceOf[FreshPage.Releasing]) }
      .takeWhile {
        case (_, Some(FreshPage.Waiting(rendered))) => !fresh(rendered, now, lifetimeNanos)
        case _                                      => false
      }
      .take(limit)
      .collect { case (key, Some(FreshPage.Waiting(rendered))) => key -> rendered }
      .toVector
    if (removes)
      (
        expired.foldLeft(state) { case (next, (key, rendered)) =>
          withFresh(next, key, Some(FreshPage.Releasing(rendered)))
        },
        expired.map(_._1)
      )
    else (expired.foldLeft(state) { case (next, (key, _)) => withoutFresh(next, key) }, Vector.empty[K])
  }

  /**
   * The removal of the state of a releasing record has returned. The record is
   * gone: it ends, or with `keepGone` it stays as [[FreshPage.Gone]] until
   * that many newer records are gone.
   */
  def freshReleased[K, C, P](state: State[K, C, P], key: K, keepGone: Int = 0): State[K, C, P] =
    slot(state, key).fresh match {
      case Some(FreshPage.Releasing(_)) =>
        val ended = withoutFresh(state, key)
        if (keepGone <= 0) ended
        else {
          val kept = withFresh(ended.copy(goneOrder = ended.goneOrder.last(key)), key, Some(FreshPage.Gone))
          if (kept.goneOrder.size <= keepGone) kept else withoutFresh(kept, kept.goneOrder.headKey)
        }
      case _ => state
    }

  /**
   * A page of a custom guard takes the id, and its state is stored in the same
   * step: its record waits from `now`, or there is none. Whatever record the
   * id had ends, also a held one. The interpreter takes this step only while
   * no removal of a state runs.
   */
  def replaced[K, C, P](state: State[K, C, P], key: K, now: Option[Long]): State[K, C, P] = {
    val ended = withoutFresh(state, key)
    now.fold(ended)(at => withFresh(ended.copy(freshOrder = ended.freshOrder.last(key)), key, Some(FreshPage.Waiting(at))))
  }

  /** The removal failed. The record is back, and a later expiry gives it out again. */
  def freshRemovalFailed[K, C, P](state: State[K, C, P], key: K): State[K, C, P] =
    slot(state, key).fresh match {
      case Some(FreshPage.Releasing(rendered)) => withFresh(state, key, Some(FreshPage.Waiting(rendered)))
      case _                                   => state
    }
}
