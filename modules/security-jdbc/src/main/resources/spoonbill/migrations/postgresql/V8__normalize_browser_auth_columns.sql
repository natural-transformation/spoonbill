-- Spoonbill V8 browser authentication normalization: PostgreSQL forward migration.
-- Drain every serving/writing binary and retention worker before running this file.
-- Run only after V4, V5, V6 and V7, in the chosen application schema.
-- This single DO statement is atomic even when the caller uses autocommit.
-- A refusal leaves all data and catalog names intact. Remediate on the current
-- version before retrying; never discard reference deletion obligations or floors.

DO $spoonbill_v8$
DECLARE
    source_table TEXT;
    scope_column TEXT;
    stored RECORD;
    device_length INTEGER;
    device_id TEXT;
    session_id TEXT;
    remainder TEXT;
    failed_rule TEXT;
BEGIN
    -- Freeze the entire affected schema before preflight, including orphaned
    -- replacement/reference/pin records which need not have a live view parent.
    LOCK TABLE spoonbill_browser_slot, spoonbill_browser_session,
        spoonbill_browser_completion, spoonbill_browser_view,
        spoonbill_view_snapshot, spoonbill_auth_ceremony,
        spoonbill_auth_material, spoonbill_browser_replacement,
        spoonbill_snapshot_reference, spoonbill_snapshot_read_pin
        IN ACCESS EXCLUSIVE MODE;

    FOREACH source_table IN ARRAY ARRAY[
        'spoonbill_browser_view', 'spoonbill_view_snapshot',
        'spoonbill_browser_replacement', 'spoonbill_snapshot_reference',
        'spoonbill_snapshot_read_pin'
    ]
    LOOP
        scope_column := CASE WHEN source_table = 'spoonbill_browser_replacement'
            THEN 'namespace' ELSE 'cookie_namespace' END;
        FOR stored IN EXECUTE format(
            'SELECT realm, %I AS namespace, view_id FROM %I ORDER BY realm, %I, view_id',
            scope_column, source_table, scope_column)
        LOOP
            failed_rule := NULL;
            -- Limit the prefix before casting so even malformed historical
            -- values produce an actionable diagnostic, never integer overflow.
            IF stored.view_id COLLATE "C" !~ '^[1-9][0-9]{0,2}:' THEN
                failed_rule := 'view key must begin with a canonical decimal device length and :';
            ELSE
                device_length := split_part(stored.view_id, ':', 1)::INTEGER;
                remainder := substring(stored.view_id FROM position(':' IN stored.view_id) + 1);
                device_id := substring(remainder FROM 1 FOR device_length);
                session_id := substring(remainder FROM device_length + 1);
                IF device_length > 128 THEN
                    failed_rule := 'device length must be between 1 and 128';
                ELSIF char_length(device_id) <> device_length THEN
                    failed_rule := 'device length prefix exceeds the available device characters';
                ELSIF device_id COLLATE "C" !~ '^[A-Za-z0-9._~-]+$' THEN
                    failed_rule := 'device characters must be ASCII letters, digits or ._~-';
                ELSIF char_length(session_id) NOT BETWEEN 1 AND 60 THEN
                    failed_rule := 'session length must be between 1 and 60';
                ELSIF session_id COLLATE "C" !~ '^[A-Za-z0-9._~-]+$' THEN
                    failed_rule := 'session characters must be ASCII letters, digits or ._~-';
                ELSIF session_id IN ('.', '..') THEN
                    failed_rule := 'session must not be . or ..';
                END IF;
            END IF;
            IF failed_rule IS NOT NULL THEN
                RAISE EXCEPTION 'Spoonbill V8 migration refused: realm=%, namespace=%, table=%, view_id=%, rule=%',
                    stored.realm, stored.namespace, source_table, stored.view_id, failed_rule
                    USING ERRCODE = '22023';
            END IF;
        END LOOP;
    END LOOP;

    -- All five tables are eligible before the first write. Canonical component
    -- characters exclude both separators, so changing the separator is injective.
    -- Clone parents, move children, then remove old parents: the snapshot foreign
    -- key stays present, immediate and valid at every statement in both directions.
    INSERT INTO spoonbill_browser_view
        (realm, cookie_namespace, view_id, binding_hash, owner_id, epoch, snapshot_revision, last_seen)
    SELECT realm, cookie_namespace, replace(view_id, ':', ','),
        binding_hash, owner_id, epoch, snapshot_revision, last_seen
    FROM spoonbill_browser_view;

    UPDATE spoonbill_view_snapshot SET view_id = replace(view_id, ':', ',');
    UPDATE spoonbill_browser_replacement SET view_id = replace(view_id, ':', ',');
    UPDATE spoonbill_snapshot_reference SET view_id = replace(view_id, ':', ',');
    UPDATE spoonbill_snapshot_read_pin SET view_id = replace(view_id, ':', ',');
    DELETE FROM spoonbill_browser_view WHERE position(':' IN view_id) > 0;

    ALTER TABLE spoonbill_browser_slot RENAME COLUMN cookie_namespace TO namespace;
    ALTER TABLE spoonbill_browser_session RENAME COLUMN cookie_namespace TO namespace;
    ALTER TABLE spoonbill_browser_completion RENAME COLUMN cookie_namespace TO namespace;
    ALTER TABLE spoonbill_browser_view RENAME COLUMN cookie_namespace TO namespace;
    ALTER TABLE spoonbill_view_snapshot RENAME COLUMN cookie_namespace TO namespace;
    ALTER TABLE spoonbill_snapshot_reference RENAME COLUMN cookie_namespace TO namespace;
    ALTER TABLE spoonbill_snapshot_read_pin RENAME COLUMN cookie_namespace TO namespace;
    ALTER TABLE spoonbill_auth_ceremony RENAME COLUMN attempt TO completion_id;
    ALTER TABLE spoonbill_auth_material RENAME COLUMN attempt TO completion_id;

    -- PostgreSQL renames a UNIQUE constraint's backing index with the constraint.
    ALTER TABLE spoonbill_auth_ceremony
        RENAME CONSTRAINT spoonbill_auth_ceremony_realm_namespace_attempt_key
        TO spoonbill_auth_ceremony_realm_namespace_completion_id_key;
    ALTER TABLE spoonbill_auth_material
        RENAME CONSTRAINT spoonbill_auth_material_realm_namespace_attempt_fkey
        TO spoonbill_auth_material_realm_namespace_completion_id_fkey;
    ALTER TABLE spoonbill_browser_completion
        RENAME CONSTRAINT spoonbill_browser_completion_realm_cookie_namespace_token__fkey
        TO spoonbill_browser_completion_realm_namespace_token_hash_fkey;
    ALTER TABLE spoonbill_browser_completion
        RENAME CONSTRAINT spoonbill_browser_completion_realm_cookie_namespace_token_h_key
        TO spoonbill_browser_completion_realm_namespace_token_hash_key;
    ALTER TABLE spoonbill_browser_session
        RENAME CONSTRAINT spoonbill_browser_session_realm_cookie_namespace_binding_h_fkey
        TO spoonbill_browser_session_realm_namespace_binding_hash_fkey;
    ALTER TABLE spoonbill_browser_session
        RENAME CONSTRAINT spoonbill_browser_session_realm_cookie_namespace_host_sessi_key
        TO spoonbill_browser_session_realm_namespace_host_session_id_key;
    ALTER TABLE spoonbill_browser_view
        RENAME CONSTRAINT spoonbill_browser_view_realm_cookie_namespace_binding_hash_fkey
        TO spoonbill_browser_view_realm_namespace_binding_hash_fkey;
    ALTER TABLE spoonbill_snapshot_reference
        RENAME CONSTRAINT spoonbill_snapshot_reference_realm_cookie_namespace_payload_key
        TO spoonbill_snapshot_reference_realm_namespace_payload_id_key;
    ALTER TABLE spoonbill_view_snapshot
        RENAME CONSTRAINT spoonbill_view_snapshot_realm_cookie_namespace_view_id_fkey
        TO spoonbill_view_snapshot_realm_namespace_view_id_fkey;
END;
$spoonbill_v8$;
