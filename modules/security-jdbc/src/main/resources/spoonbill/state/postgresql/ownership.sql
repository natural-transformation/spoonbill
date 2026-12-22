-- Internal schema for the storage ownership protocol. Install once in a
-- dedicated schema. All operations on one store take the same row lock.
CREATE TABLE spoonbill_state_store (
  store_id uuid PRIMARY KEY,
  namespace_kind text NOT NULL CHECK (namespace_kind IN ('Unguarded', 'Guarded', 'Projected')),
  lease_for bigint NOT NULL CHECK (lease_for BETWEEN 1 AND 2305843009213693951),
  render_for bigint NOT NULL CHECK (render_for BETWEEN 1 AND 2305843009213693951),
  commit_within bigint NOT NULL CHECK (commit_within BETWEEN 1 AND 2305843009213693951),
  retry_for bigint NOT NULL CHECK (retry_for BETWEEN 1 AND 2305843009213693951),
  max_instances integer NOT NULL CHECK (max_instances > 0),
  max_unclaimed integer NOT NULL CHECK (max_unclaimed > 0),
  max_views integer NOT NULL CHECK (max_views > 0),
  max_operations integer NOT NULL CHECK (max_operations > 0),
  max_renewals integer NOT NULL,
  max_releases integer NOT NULL,
  CHECK ((max_renewals = 0 AND max_releases = 0) OR
         (max_renewals > 0 AND max_releases >= 2 AND max_renewals::bigint + max_releases < max_operations)),
  max_nodes integer NOT NULL CHECK (max_nodes > 0),
  max_bytes integer NOT NULL CHECK (max_bytes > 0),
  used_operations integer NOT NULL DEFAULT 0 CHECK (used_operations BETWEEN 0 AND max_operations),
  used_renewals integer NOT NULL DEFAULT 0 CHECK (used_renewals >= 0),
  used_releases integer NOT NULL DEFAULT 0 CHECK (used_releases >= 0),
  CHECK (used_renewals::bigint + used_releases <= used_operations),
  observed_ms bigint NOT NULL DEFAULT 0,
  last_operation bigint NOT NULL DEFAULT 0,
  last_generation bigint NOT NULL DEFAULT 0
);

CREATE TABLE spoonbill_state_epoch (
  store_id uuid REFERENCES spoonbill_state_store,
  epoch bigint NOT NULL,
  instance_id uuid NOT NULL,
  deadline bigint NOT NULL,
  PRIMARY KEY (store_id, epoch)
);

CREATE TABLE spoonbill_state_page (
  store_id uuid REFERENCES spoonbill_state_store,
  view_key text COLLATE "C" NOT NULL,
  generation bigint NOT NULL,
  phase text NOT NULL CHECK (phase IN ('Rendering', 'Fresh', 'Owned', 'Retained')),
  reservation bigint,
  deadline bigint,
  epoch bigint,
  acquisition bigint,
  revision bigint,
  keep_ms bigint,
  provisional boolean NOT NULL DEFAULT false CHECK (NOT provisional OR phase = 'Owned'),
  PRIMARY KEY (store_id, view_key),
  FOREIGN KEY (store_id, epoch) REFERENCES spoonbill_state_epoch,
  CHECK ((phase = 'Rendering') = (reservation IS NOT NULL)),
  CHECK ((phase IN ('Owned', 'Retained')) = (revision IS NOT NULL)),
  CHECK ((phase = 'Owned') = (deadline IS NULL)),
  CHECK ((phase IN ('Rendering', 'Owned')) = (epoch IS NOT NULL)),
  CHECK ((phase = 'Owned') = (acquisition IS NOT NULL)),
  CHECK ((phase = 'Owned') = (keep_ms IS NOT NULL))
);
CREATE INDEX ON spoonbill_state_page (store_id, epoch);

-- Node addresses can be deeper than a PostgreSQL index entry. Access the
-- bounded set for a single page and compare full addresses under the lock.
CREATE TABLE spoonbill_state_node (
  store_id uuid NOT NULL,
  view_key text COLLATE "C" NOT NULL,
  node_id text COLLATE "C" NOT NULL,
  payload bytea NOT NULL,
  FOREIGN KEY (store_id, view_key) REFERENCES spoonbill_state_page ON DELETE CASCADE
);
CREATE INDEX ON spoonbill_state_node (store_id, view_key);

-- A pending operation keeps the submitted identities, even if they name
-- another store. No command, payload or caller clock accompanies commit.
CREATE TABLE spoonbill_state_operation (
  store_id uuid REFERENCES spoonbill_state_store,
  operation_id bigint NOT NULL,
  deadline bigint NOT NULL,
  forget_at bigint NOT NULL,
  action text NOT NULL,
  instance_id uuid,
  lease_store uuid,
  epoch bigint,
  page_store uuid,
  view_key text COLLATE "C",
  generation bigint,
  reservation bigint,
  acquisition bigint,
  revision bigint,
  node_id text COLLATE "C",
  payload bytea,
  duration_ms bigint CHECK (duration_ms BETWEEN 0 AND 2305843009213693951),
  candidate_deadline bigint,
  outcome text NOT NULL DEFAULT 'Pending',
  PRIMARY KEY (store_id, operation_id)
);
CREATE INDEX ON spoonbill_state_operation (store_id, forget_at);
CREATE INDEX ON spoonbill_state_operation (store_id, deadline) WHERE outcome = 'Pending';

CREATE FUNCTION spoonbill_state_millis() RETURNS bigint LANGUAGE sql VOLATILE AS $$
  SELECT floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint
$$;

-- The store row orders reads, decisions and capacity checks across processes.
-- Sample only after waiting for the lock. Refuse a clock regression until
-- the database clock reaches the last committed observation again.
CREATE FUNCTION spoonbill_state_tick(sid uuid) RETURNS spoonbill_state_store LANGUAGE plpgsql AS $$
DECLARE
  s spoonbill_state_store;
  sampled bigint;
BEGIN
  SELECT * INTO STRICT s FROM spoonbill_state_store WHERE store_id = sid FOR UPDATE;
  sampled := spoonbill_state_millis();
  IF sampled IS NULL OR sampled < s.observed_ms OR sampled > 4611686018427387903 THEN
    RAISE EXCEPTION 'Invalid storage clock';
  END IF;
  IF sampled > s.observed_ms THEN
    -- Settlement and expiry leave a replayable receipt. Only forgetting
    -- it returns the place to its original class.
    WITH forgotten AS (
      DELETE FROM spoonbill_state_operation WHERE store_id = sid AND forget_at <= sampled RETURNING action
    ), counts AS (
      SELECT count(*) AS total, count(*) FILTER (WHERE action = 'Renew') AS renewals,
             count(*) FILTER (WHERE action = 'Release') AS releases
      FROM forgotten
    )
    UPDATE spoonbill_state_store st SET observed_ms = sampled,
      used_operations = st.used_operations - counts.total,
      used_renewals = st.used_renewals - counts.renewals,
      used_releases = st.used_releases - counts.releases
    FROM counts WHERE st.store_id = sid RETURNING st.* INTO STRICT s;
    UPDATE spoonbill_state_operation SET outcome = 'Expired', payload = NULL
      WHERE store_id = sid AND outcome = 'Pending' AND deadline <= sampled;
  END IF;
  RETURN s;
END
$$;

-- Stop an exact epoch under the same lock as renewal, publication and edits.
-- Repeating the call after a lost reply cannot extend retention or touch a
-- successor. The original registration and command receipts remain replayable.
CREATE FUNCTION spoonbill_state_retire_v1(sid uuid, inst uuid, lease_epoch bigint)
RETURNS void LANGUAGE plpgsql AS $$
DECLARE
  s spoonbill_state_store := spoonbill_state_tick(sid);
  ended bigint;
BEGIN
  UPDATE spoonbill_state_epoch SET deadline = least(deadline, s.observed_ms)
    WHERE store_id = sid AND instance_id = inst AND epoch = lease_epoch
    RETURNING deadline INTO ended;
  IF NOT FOUND THEN RETURN; END IF;

  -- Apply the recorded crash policy from the earlier of expiry and stop.
  -- A retained page detaches from the epoch, just as on individual release.
  UPDATE spoonbill_state_page SET phase = 'Retained', deadline = ended + keep_ms,
      epoch = NULL, acquisition = NULL, keep_ms = NULL
    WHERE store_id = sid AND epoch = lease_epoch AND phase = 'Owned'
      AND NOT provisional AND keep_ms > 0 AND s.observed_ms < ended + keep_ms;

  -- Only unfinished renders and owners that cannot be kept remain attached.
  -- Publication detaches a fresh page before another host can claim it.
  DELETE FROM spoonbill_state_page WHERE store_id = sid AND epoch = lease_epoch
    AND phase IN ('Rendering', 'Owned');
END
$$;

-- Observation and admission must agree on eligibility. Both run with the
-- store locked, using the counts returned by the current clock sample.
CREATE FUNCTION spoonbill_state_can_admit(s spoonbill_state_store, cmd text)
RETURNS boolean LANGUAGE sql IMMUTABLE AS $$
  SELECT (s).last_operation < 9223372036854775807 AND
    CASE WHEN (s).max_renewals = 0 THEN (s).used_operations < (s).max_operations
         WHEN cmd = 'Renew' THEN (s).used_renewals < (s).max_renewals
         WHEN cmd = 'Release' THEN (s).used_releases < (s).max_releases
         ELSE (s).used_operations - (s).used_renewals - (s).used_releases <
              (s).max_operations - (s).max_renewals - (s).max_releases END
$$;

-- A new owner needs room for a release and one lost admission.
-- Retained pages occupy a view slot but have no release obligation.
CREATE FUNCTION spoonbill_state_can_own(s spoonbill_state_store, fresh boolean)
RETURNS boolean LANGUAGE sql STABLE AS $$
  SELECT (NOT fresh OR count(*) < (s).max_views) AND
         ((s).max_releases = 0 OR
          (s).used_releases + 2 * (count(*) FILTER (WHERE phase = 'Owned') + 1) <= (s).max_releases)
  FROM spoonbill_state_page WHERE store_id = (s).store_id AND phase IN ('Owned', 'Retained')
$$;

-- Before authorization, return only the source. Zero means fresh, a
-- positive value names the exact retained revision, NULL refuses.
CREATE FUNCTION spoonbill_state_source_v1(
  sid uuid, k text, gen bigint, inst uuid, lease_epoch bigint
) RETURNS bigint LANGUAGE plpgsql AS $$
DECLARE
  s spoonbill_state_store := spoonbill_state_tick(sid);
  p spoonbill_state_page;
BEGIN
  IF s.namespace_kind = 'Unguarded' OR NOT spoonbill_state_can_admit(s, 'AcquireGuarded') OR
     NOT EXISTS (SELECT FROM spoonbill_state_epoch WHERE store_id = sid AND epoch = lease_epoch
                 AND instance_id = inst AND deadline > s.observed_ms) THEN
    RETURN NULL;
  END IF;
  SELECT * INTO p FROM spoonbill_state_page
    WHERE store_id = sid AND view_key = k AND generation = gen AND deadline > s.observed_ms
      AND (phase = 'Fresh' OR (phase = 'Retained' AND revision BETWEEN 1 AND 9223372036854775806));
  IF NOT FOUND OR NOT spoonbill_state_can_own(s, p.phase = 'Fresh') THEN RETURN NULL; END IF;
  RETURN coalesce(p.revision, 0);
END
$$;

CREATE FUNCTION spoonbill_state_admit_v3(
  sid uuid, cmd text, inst uuid, lease_sid uuid, lease_epoch bigint, page_sid uuid,
  k text, gen bigint, token bigint, owner_id bigint, rev bigint, node text, bytes bytea,
  duration_ms bigint, candidate_deadline bigint
) RETURNS bigint LANGUAGE plpgsql AS $$
DECLARE
  s spoonbill_state_store := spoonbill_state_tick(sid);
  op bigint;
BEGIN
  -- Even a pending command in a projected store must not contain state.
  -- Refusal consumes no id. Zero signals a policy mismatch, NULL capacity.
  IF s.namespace_kind = 'Projected' AND
     (cmd IN ('Write', 'Delete') OR octet_length(bytes) > 0 OR (cmd = 'PublishFor' AND bytes IS NULL)) THEN
    RETURN 0;
  END IF;
  IF octet_length(bytes) > s.max_bytes OR NOT spoonbill_state_can_admit(s, cmd) THEN
    RETURN NULL;
  END IF;
  IF cmd IN ('Recover', 'RecoverRoot') THEN
    -- Only unguarded recovery observes here. Guarded acquisition must
    -- preserve the revision observed before the guard was opened.
    SELECT revision INTO rev FROM spoonbill_state_page
      WHERE store_id = sid AND page_sid = sid AND view_key = k AND generation = gen AND phase = 'Retained';
  END IF;
  op := s.last_operation + 1;
  UPDATE spoonbill_state_store SET last_operation = op, used_operations = used_operations + 1,
    used_renewals = used_renewals + (cmd = 'Renew')::integer,
    used_releases = used_releases + (cmd = 'Release')::integer
    WHERE store_id = sid;
  INSERT INTO spoonbill_state_operation
    (store_id, operation_id, deadline, forget_at, action, instance_id, lease_store, epoch,
     page_store, view_key, generation, reservation, acquisition, revision, node_id, payload,
     duration_ms, candidate_deadline)
    VALUES (sid, op, s.observed_ms + s.commit_within, s.observed_ms + s.commit_within + s.retry_for,
      cmd, inst, lease_sid, lease_epoch, page_sid, k, gen, token, owner_id, rev, node, bytes,
      duration_ms, candidate_deadline);
  RETURN op;
END
$$;

-- Only result fields cross the wire, never the bytes of a pending command.
CREATE TYPE spoonbill_state_result AS (
  outcome text, instance_id uuid, epoch bigint, view_key text, generation bigint, revision bigint
);

CREATE FUNCTION spoonbill_state_settle(sid uuid, op bigint, mode text)
RETURNS SETOF spoonbill_state_result LANGUAGE plpgsql AS $$
DECLARE
  s spoonbill_state_store := spoonbill_state_tick(sid);
  t bigint := s.observed_ms;
  o spoonbill_state_operation;
  p spoonbill_state_page;
  e spoonbill_state_epoch;
  live boolean;
  same_page boolean;
  same_owner boolean;
  guarded boolean;
  retire_at bigint;
  keep bigint;
BEGIN
  SELECT * INTO o FROM spoonbill_state_operation WHERE store_id = sid AND operation_id = op;
  IF NOT FOUND THEN RETURN; END IF;
  IF o.outcome <> 'Pending' OR mode = 'resolve' THEN
    RETURN NEXT (o.outcome, o.instance_id, o.epoch, o.view_key, o.generation, o.revision)::spoonbill_state_result;
    RETURN;
  END IF;

  SELECT * INTO p FROM spoonbill_state_page WHERE store_id = sid AND view_key = o.view_key;
  SELECT * INTO e FROM spoonbill_state_epoch
    WHERE store_id = sid AND o.lease_store = sid AND epoch = o.epoch AND instance_id = o.instance_id;
  live := e.deadline IS NOT NULL AND t < e.deadline;
  same_page := coalesce(o.page_store = sid AND p.generation = o.generation, false);
  same_owner := same_page AND p.phase = 'Owned' AND p.epoch = e.epoch AND p.acquisition = o.acquisition;

  IF mode = 'cancel' THEN
    o.outcome := 'Cancelled';
  ELSIF mode IS DISTINCT FROM 'commit' THEN
    RAISE EXCEPTION 'Invalid storage operation';
  ELSIF o.action = 'Register' THEN
    IF EXISTS (SELECT FROM spoonbill_state_epoch
               WHERE store_id = sid AND instance_id = o.instance_id AND deadline > t) THEN
      o.outcome := 'AlreadyActive';
    ELSIF (SELECT count(*) FROM spoonbill_state_epoch WHERE store_id = sid AND deadline > t) >= s.max_instances THEN
      o.outcome := 'Capacity';
    ELSE
      -- Unswept owners need the crash deadline. Reservations still need
      -- the epoch identity for exact abort and expiry after lease loss.
      DELETE FROM spoonbill_state_epoch ex WHERE ex.store_id = sid AND ex.deadline <= t
        AND NOT EXISTS (SELECT FROM spoonbill_state_page pg WHERE pg.store_id = sid AND pg.epoch = ex.epoch);
      INSERT INTO spoonbill_state_epoch VALUES (sid, op, o.instance_id, t + s.lease_for);
      o.outcome := 'Registered';
    END IF;
  ELSIF o.action = 'Renew' THEN
    IF live THEN
      UPDATE spoonbill_state_epoch SET deadline = t + s.lease_for WHERE store_id = sid AND epoch = e.epoch;
      o.outcome := 'Renewed';
    ELSE
      o.outcome := 'Lost';
    END IF;
  ELSIF o.action = 'ReserveFor' THEN
    IF NOT live THEN
      o.outcome := 'Lost';
    ELSIF p.generation IS NOT NULL THEN
      o.outcome := 'Conflict';
    ELSIF s.last_generation = 9223372036854775807 OR
          (SELECT count(*) FROM spoonbill_state_page WHERE store_id = sid AND phase IN ('Rendering', 'Fresh'))
            >= s.max_unclaimed THEN
      o.outcome := 'Capacity';
    ELSE
      o.generation := s.last_generation + 1;
      UPDATE spoonbill_state_store SET last_generation = o.generation WHERE store_id = sid;
      INSERT INTO spoonbill_state_page (store_id, view_key, generation, phase, reservation, epoch, deadline)
        VALUES (sid, o.view_key, o.generation, 'Rendering', op, e.epoch, t + s.render_for);
      o.outcome := 'Reserved';
    END IF;
  ELSIF o.action IN ('PublishFor', 'Abort') THEN
    IF o.action = 'PublishFor' AND NOT live THEN
      o.outcome := 'Lost';
    ELSIF NOT same_page OR p.phase <> 'Rendering' OR p.reservation IS DISTINCT FROM o.reservation
          OR p.epoch IS DISTINCT FROM e.epoch THEN
      o.outcome := 'Stale';
    ELSIF o.action = 'Abort' THEN
      DELETE FROM spoonbill_state_page WHERE store_id = sid AND view_key = o.view_key;
      o.outcome := 'Released';
    ELSIF t >= p.deadline THEN
      o.outcome := 'Expired';
    ELSE
      UPDATE spoonbill_state_page SET phase = 'Fresh', reservation = NULL, epoch = NULL, deadline = t + o.duration_ms
        WHERE store_id = sid AND view_key = o.view_key;
      INSERT INTO spoonbill_state_node VALUES (sid, o.view_key, '1', o.payload);
      o.outcome := 'Published';
    END IF;
  ELSIF o.action IN ('Claim', 'Recover', 'RecoverRoot', 'AcquireGuarded', 'AcquireProvisional') THEN
    guarded := o.action IN ('AcquireGuarded', 'AcquireProvisional');
    IF guarded IS DISTINCT FROM (s.namespace_kind <> 'Unguarded') OR
       (s.namespace_kind = 'Projected' AND o.action <> 'AcquireProvisional') THEN o.outcome := 'Stale';
    ELSIF NOT live THEN o.outcome := 'Lost';
    -- NULL revision names a fresh page. Matching the generation alone
    -- would let an old guard acquire a later retirement of that page.
    ELSIF guarded AND (NOT same_page OR p.phase NOT IN ('Fresh', 'Retained') OR
                       p.revision IS DISTINCT FROM o.revision OR t >= p.deadline) THEN o.outcome := 'Stale';
    ELSIF p.generation IS NULL THEN o.outcome := 'Missing';
    ELSIF NOT same_page THEN o.outcome := 'Stale';
    ELSIF p.phase = 'Owned' THEN o.outcome := 'AlreadyOwned';
    ELSIF p.phase = 'Rendering' OR (p.phase = 'Retained' AND o.action = 'Claim') THEN o.outcome := 'NotFresh';
    ELSIF t >= p.deadline THEN o.outcome := 'Expired';
    ELSIF p.phase = 'Fresh' AND o.action IN ('Recover', 'RecoverRoot') THEN o.outcome := 'NotRetained';
    ELSIF p.phase = 'Retained' AND p.revision IS DISTINCT FROM o.revision THEN o.outcome := 'Stale';
    ELSIF p.revision = 9223372036854775807 OR NOT spoonbill_state_can_own(s, p.phase = 'Fresh') THEN
      o.outcome := 'Capacity';
    ELSE
      o.revision := coalesce(p.revision, 0) + 1;
      IF o.action = 'RecoverRoot' OR (guarded AND p.phase = 'Retained') THEN
        DELETE FROM spoonbill_state_node WHERE store_id = sid AND view_key = o.view_key AND node_id <> '1';
      END IF;
      UPDATE spoonbill_state_page SET phase = 'Owned', deadline = NULL, epoch = e.epoch,
        acquisition = op, revision = o.revision, keep_ms = o.duration_ms, provisional = (o.action = 'AcquireProvisional')
        WHERE store_id = sid AND view_key = o.view_key;
      o.outcome := 'Claimed';
    END IF;
  ELSIF o.action IN ('Write', 'Delete', 'Release', 'Confirm') THEN
    IF o.action = 'Confirm' AND s.namespace_kind = 'Unguarded' THEN
      o.outcome := 'Stale';
    ELSIF NOT live OR same_owner IS NOT TRUE THEN
      o.outcome := 'Lost';
    ELSIF o.action = 'Confirm' THEN
      IF NOT p.provisional THEN
        o.outcome := 'Stale';
      ELSE
        UPDATE spoonbill_state_page SET provisional = false WHERE store_id = sid AND view_key = o.view_key;
        o.outcome := 'Confirmed';
      END IF;
    ELSIF o.action = 'Release' THEN
      -- Release acts on the current revision, including a write whose reply was lost.
      retire_at := t;
      keep := o.duration_ms;
    ELSIF p.revision IS DISTINCT FROM o.revision THEN
      o.outcome := 'Stale';
    ELSIF p.revision = 9223372036854775807 OR (o.action = 'Write' AND
        (SELECT count(*) >= s.max_nodes OR
                coalesce(sum(octet_length(payload)), 0) + octet_length(o.payload) > s.max_bytes
         FROM spoonbill_state_node WHERE store_id = sid AND view_key = o.view_key AND node_id <> o.node_id)) THEN
      o.outcome := 'Capacity';
    ELSE
      DELETE FROM spoonbill_state_node WHERE store_id = sid AND view_key = o.view_key AND node_id = o.node_id;
      IF o.action = 'Write' THEN
        INSERT INTO spoonbill_state_node VALUES (sid, o.view_key, o.node_id, o.payload);
      END IF;
      o.revision := p.revision + 1;
      UPDATE spoonbill_state_page SET revision = o.revision WHERE store_id = sid AND view_key = o.view_key;
      o.outcome := 'Changed';
    END IF;
  ELSIF o.action = 'ExpireOwned' THEN
    IF same_owner AND o.revision = p.revision AND e.deadline = o.candidate_deadline AND e.deadline <= t THEN
      retire_at := e.deadline;
      keep := p.keep_ms;
    ELSE
      o.outcome := 'Stale';
    END IF;
  ELSIF o.action IN ('ExpireRendering', 'ExpireFresh', 'ExpireRetained') THEN
    IF same_page AND o.action = ('Expire' || p.phase) AND p.deadline = o.candidate_deadline AND p.deadline <= t
       AND (p.phase <> 'Rendering' OR (p.reservation = o.reservation AND p.epoch = e.epoch))
       AND (p.phase <> 'Retained' OR p.revision = o.revision) THEN
      DELETE FROM spoonbill_state_page WHERE store_id = sid AND view_key = o.view_key;
      o.outcome := 'Released';
    ELSE
      o.outcome := 'Stale';
    END IF;
  ELSE
    RAISE EXCEPTION 'Invalid storage command';
  END IF;

  IF retire_at IS NOT NULL THEN
    -- Neither a release policy nor a crash policy can save a provisional root.
    IF NOT p.provisional AND keep > 0 AND t < retire_at + keep THEN
      UPDATE spoonbill_state_page SET phase = 'Retained', deadline = retire_at + keep,
        epoch = NULL, acquisition = NULL, keep_ms = NULL WHERE store_id = sid AND view_key = o.view_key;
    ELSE
      DELETE FROM spoonbill_state_page WHERE store_id = sid AND view_key = o.view_key;
    END IF;
    o.outcome := 'Released';
  END IF;

  UPDATE spoonbill_state_operation SET outcome = o.outcome, generation = o.generation,
    revision = o.revision, payload = NULL WHERE store_id = sid AND operation_id = op;
  RETURN NEXT (o.outcome, o.instance_id, o.epoch, o.view_key, o.generation, o.revision)::spoonbill_state_result;
END
$$;

-- Both halves of a read validate the same owner against the latest committed
-- clock floor. The page and all nodes in the second query share one snapshot.
CREATE VIEW spoonbill_state_live AS
  SELECT p.store_id, p.view_key, p.generation, e.instance_id, p.epoch, p.acquisition, p.revision
  FROM spoonbill_state_page p
  JOIN spoonbill_state_epoch e ON e.store_id = p.store_id AND e.epoch = p.epoch
  JOIN spoonbill_state_store s ON s.store_id = p.store_id
  WHERE p.phase = 'Owned' AND e.deadline > s.observed_ms;

-- Only the revision crosses the wire while this statement owns the store lock.
CREATE FUNCTION spoonbill_state_current(
  sid uuid, k text, gen bigint, inst uuid, lease_epoch bigint, owner_id bigint
) RETURNS bigint LANGUAGE plpgsql AS $$
BEGIN
  PERFORM spoonbill_state_tick(sid);
  RETURN (SELECT revision FROM spoonbill_state_live
    WHERE store_id = sid AND view_key = k AND generation = gen
      AND instance_id = inst AND epoch = lease_epoch AND acquisition = owner_id);
END
$$;

-- A reservation or publication receipt can outlive the corresponding row.
-- Recheck eligibility without returning payload bytes or extending a deadline.
CREATE FUNCTION spoonbill_state_render_v1(
  sid uuid, k text, gen bigint, inst uuid, lease_epoch bigint, token bigint, published boolean
) RETURNS text LANGUAGE plpgsql AS $$
DECLARE
  s spoonbill_state_store := spoonbill_state_tick(sid);
  until_ms bigint;
BEGIN
  IF NOT EXISTS (SELECT FROM spoonbill_state_epoch WHERE store_id = sid AND epoch = lease_epoch
                 AND instance_id = inst AND deadline > s.observed_ms) THEN
    RETURN 'Lost';
  END IF;
  -- Publication detaches the row from the renderer. Its exact generation
  -- must still be fresh when we check it before returning the response.
  SELECT deadline INTO until_ms FROM spoonbill_state_page
    WHERE store_id = sid AND view_key = k AND generation = gen
      AND ((published AND phase = 'Fresh') OR
           (NOT published AND phase = 'Rendering' AND epoch = lease_epoch AND reservation = token));
  IF NOT FOUND THEN RETURN 'Stale'; END IF;
  IF until_ms <= s.observed_ms THEN RETURN 'Expired'; END IF;
  RETURN 'Ready';
END
$$;

-- The caller advances the clock in a separate short statement. Returning a
-- large batch of hints must not hold up renewals. Expire rechecks each hint.
CREATE FUNCTION spoonbill_state_due(sid uuid, batch integer)
RETURNS TABLE (phase text, view_key text, generation bigint, reservation bigint, instance_id uuid,
               epoch bigint, acquisition bigint, revision bigint, deadline bigint) LANGUAGE sql STABLE AS $$
  SELECT p.phase, p.view_key, p.generation, p.reservation, e.instance_id, p.epoch, p.acquisition,
         p.revision, coalesce(p.deadline, e.deadline)
  FROM spoonbill_state_page p
  JOIN spoonbill_state_store s ON s.store_id = p.store_id
  LEFT JOIN spoonbill_state_epoch e ON e.store_id = p.store_id AND e.epoch = p.epoch
  WHERE p.store_id = sid AND coalesce(p.deadline, e.deadline) <= s.observed_ms
  ORDER BY coalesce(p.deadline, e.deadline), CASE WHEN p.phase = 'Owned' THEN -p.epoch ELSE p.generation END, p.view_key
  LIMIT batch
$$;
