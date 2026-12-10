package spoonbill.server.internal.services

/**
 * What the table of views holds for a session: its view, or that its stored
 * state reads as no state. The second is an expected answer and no error, so
 * it goes through the table as a value: an effect's error channel may wrap an
 * error, and a runtime may print one that nobody handles. It answers the
 * attach that read the state and every attach that waited for it, and the
 * first takes it out of the table at its end (ADR 0006).
 */
private[services] enum RegisteredView[+A] {
  case View(app: A)
  case Unreadable
}
