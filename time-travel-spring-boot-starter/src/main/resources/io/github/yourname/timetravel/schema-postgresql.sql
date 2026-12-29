-- time-travel: override table, call history, configuration audit (PostgreSQL).
-- Safe to run more than once. The starter runs this file itself when time-travel.init-schema=true.

-- The single row that controls the application's clock.
--   FROZEN: every call returns target_time. After freeze_max_seconds (counted from the moment the row was
--           set) the clock resumes from target_time, so loops waiting for a deadline can finish.
--   OFFSET: every call returns the real time plus offset_seconds (negative values go back in time).
CREATE TABLE IF NOT EXISTS time_travel_override (
    id                 smallint    PRIMARY KEY DEFAULT 1,
    enabled            boolean     NOT NULL DEFAULT false,
    travel_mode        varchar(10) NOT NULL DEFAULT 'FROZEN',
    target_time        timestamp,
    freeze_max_seconds integer     NOT NULL DEFAULT 300,
    offset_seconds     bigint      NOT NULL DEFAULT 0,
    note               text,
    anchored_at        timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_by         text        NOT NULL DEFAULT session_user,
    CONSTRAINT time_travel_override_single CHECK (id = 1),
    CONSTRAINT time_travel_override_mode CHECK (travel_mode IN ('FROZEN', 'OFFSET')),
    CONSTRAINT time_travel_override_target
        CHECK (NOT enabled OR travel_mode <> 'FROZEN' OR target_time IS NOT NULL),
    CONSTRAINT time_travel_override_freeze CHECK (freeze_max_seconds > 0)
);

-- One row per call the library answered with a fake time: what was asked, from where, and what it got.
-- called_at is the real time. Written only while time-travel.trace-calls=true.
CREATE TABLE IF NOT EXISTS time_travel_history (
    id            bigserial     PRIMARY KEY,
    called_at     timestamptz   NOT NULL DEFAULT clock_timestamp(),
    returned_time timestamp     NOT NULL,
    travel_mode   varchar(10)   NOT NULL,
    api           varchar(200),
    caller        varchar(1000),
    thread_name   varchar(200)
);

-- One row per change of the override row. changed_at is the real time.
CREATE TABLE IF NOT EXISTS time_travel_audit (
    id                     bigserial   PRIMARY KEY,
    changed_at             timestamptz NOT NULL DEFAULT clock_timestamp(),
    changed_by             text        NOT NULL DEFAULT session_user,
    operation              varchar(10) NOT NULL,
    old_enabled            boolean,
    old_travel_mode        varchar(10),
    old_target_time        timestamp,
    old_freeze_max_seconds integer,
    old_offset_seconds     bigint,
    new_enabled            boolean,
    new_travel_mode        varchar(10),
    new_target_time        timestamp,
    new_freeze_max_seconds integer,
    new_offset_seconds     bigint,
    note                   text
);

-- Writes an audit row and resets anchored_at whenever enabled / travel_mode / target_time /
-- freeze_max_seconds / offset_seconds appear in the SET list, even with an unchanged value: re-running
-- the same UPDATE restarts the freeze window.
CREATE OR REPLACE FUNCTION time_travel_override_audit() RETURNS trigger AS $tt$
BEGIN
    IF TG_OP = 'DELETE' THEN
        EXECUTE format(
            'INSERT INTO %I.time_travel_audit (operation, old_enabled, old_travel_mode, old_target_time, '
            'old_freeze_max_seconds, old_offset_seconds) VALUES ($1, $2, $3, $4, $5, $6)', TG_TABLE_SCHEMA)
            USING TG_OP, OLD.enabled, OLD.travel_mode, OLD.target_time, OLD.freeze_max_seconds,
                  OLD.offset_seconds;
        RETURN OLD;
    END IF;

    NEW.anchored_at := clock_timestamp();
    NEW.updated_by := session_user;

    IF TG_OP = 'INSERT' THEN
        EXECUTE format(
            'INSERT INTO %I.time_travel_audit (operation, new_enabled, new_travel_mode, new_target_time, '
            'new_freeze_max_seconds, new_offset_seconds, note) VALUES ($1, $2, $3, $4, $5, $6, $7)',
            TG_TABLE_SCHEMA)
            USING TG_OP, NEW.enabled, NEW.travel_mode, NEW.target_time, NEW.freeze_max_seconds,
                  NEW.offset_seconds, NEW.note;
    ELSE
        EXECUTE format(
            'INSERT INTO %I.time_travel_audit (operation, old_enabled, old_travel_mode, old_target_time, '
            'old_freeze_max_seconds, old_offset_seconds, new_enabled, new_travel_mode, new_target_time, '
            'new_freeze_max_seconds, new_offset_seconds, note) '
            'VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12)', TG_TABLE_SCHEMA)
            USING TG_OP, OLD.enabled, OLD.travel_mode, OLD.target_time, OLD.freeze_max_seconds,
                  OLD.offset_seconds, NEW.enabled, NEW.travel_mode, NEW.target_time, NEW.freeze_max_seconds,
                  NEW.offset_seconds, NEW.note;
    END IF;
    RETURN NEW;
END;
$tt$ LANGUAGE plpgsql;

DO $do$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_trigger
        WHERE tgname = 'time_travel_override_audit'
          AND tgrelid = 'time_travel_override'::regclass
    ) THEN
        CREATE TRIGGER time_travel_override_audit
            BEFORE INSERT OR DELETE
                OR UPDATE OF enabled, travel_mode, target_time, freeze_max_seconds, offset_seconds
            ON time_travel_override
            FOR EACH ROW EXECUTE PROCEDURE time_travel_override_audit();
    END IF;
END;
$do$;

-- The single configuration row, disabled by default.
INSERT INTO time_travel_override (id, enabled)
SELECT 1, false
WHERE NOT EXISTS (SELECT 1 FROM time_travel_override);
