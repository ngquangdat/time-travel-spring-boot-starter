-- time-travel: override table, call history, configuration audit (Oracle 11g or later).
-- Blocks are separated by a line containing only "/", so the file also runs in SQL*Plus / SQL Developer.
-- Safe to run more than once. The starter runs this file itself when time-travel.init-schema=true.
-- NOTE: "mode" is a reserved word in Oracle, hence the column name travel_mode.

-- The single row that controls the application's clock.
--   FROZEN: every call returns target_time. After freeze_max_seconds (counted from the moment the row was
--           set) the clock resumes from target_time, so loops waiting for a deadline can finish.
--   OFFSET: every call returns the real time plus offset_seconds (negative values go back in time).
BEGIN
    EXECUTE IMMEDIATE q'[
        CREATE TABLE time_travel_override (
            id                 NUMBER(1)      DEFAULT 1 NOT NULL,
            enabled            NUMBER(1)      DEFAULT 0 NOT NULL,
            travel_mode        VARCHAR2(10)   DEFAULT 'FROZEN' NOT NULL,
            target_time        TIMESTAMP,
            freeze_max_seconds NUMBER(10)     DEFAULT 300 NOT NULL,
            offset_seconds     NUMBER(18)     DEFAULT 0 NOT NULL,
            note               VARCHAR2(4000),
            anchored_at        TIMESTAMP WITH TIME ZONE DEFAULT SYSTIMESTAMP NOT NULL,
            updated_by         VARCHAR2(128)  DEFAULT USER NOT NULL,
            CONSTRAINT time_travel_override_pk PRIMARY KEY (id),
            CONSTRAINT time_travel_override_single CHECK (id = 1),
            CONSTRAINT time_travel_override_enabled CHECK (enabled IN (0, 1)),
            CONSTRAINT time_travel_override_mode CHECK (travel_mode IN ('FROZEN', 'OFFSET')),
            CONSTRAINT time_travel_override_target
                CHECK (enabled = 0 OR travel_mode <> 'FROZEN' OR target_time IS NOT NULL),
            CONSTRAINT time_travel_override_freeze CHECK (freeze_max_seconds > 0)
        )]';
EXCEPTION
    WHEN OTHERS THEN
        IF SQLCODE != -955 THEN
            RAISE;
        END IF;
END;
/

-- One row per call the library answered with a fake time: what was asked, from where, and what it got.
-- called_at is the real time. Written only while time-travel.trace-calls=true.
BEGIN
    EXECUTE IMMEDIATE q'[
        CREATE TABLE time_travel_history (
            id            NUMBER(19)     NOT NULL,
            called_at     TIMESTAMP WITH TIME ZONE DEFAULT SYSTIMESTAMP NOT NULL,
            returned_time TIMESTAMP      NOT NULL,
            travel_mode   VARCHAR2(10)   NOT NULL,
            api           VARCHAR2(200),
            caller        VARCHAR2(1000),
            thread_name   VARCHAR2(200),
            CONSTRAINT time_travel_history_pk PRIMARY KEY (id)
        )]';
EXCEPTION
    WHEN OTHERS THEN
        IF SQLCODE != -955 THEN
            RAISE;
        END IF;
END;
/

BEGIN
    EXECUTE IMMEDIATE 'CREATE SEQUENCE time_travel_history_seq START WITH 1 INCREMENT BY 1 CACHE 100';
EXCEPTION
    WHEN OTHERS THEN
        IF SQLCODE != -955 THEN
            RAISE;
        END IF;
END;
/

-- One row per change of the override row. changed_at is the real time.
BEGIN
    EXECUTE IMMEDIATE q'[
        CREATE TABLE time_travel_audit (
            id                     NUMBER(19)     NOT NULL,
            changed_at             TIMESTAMP WITH TIME ZONE DEFAULT SYSTIMESTAMP NOT NULL,
            changed_by             VARCHAR2(128)  DEFAULT USER NOT NULL,
            operation              VARCHAR2(10)   NOT NULL,
            old_enabled            NUMBER(1),
            old_travel_mode        VARCHAR2(10),
            old_target_time        TIMESTAMP,
            old_freeze_max_seconds NUMBER(10),
            old_offset_seconds     NUMBER(18),
            new_enabled            NUMBER(1),
            new_travel_mode        VARCHAR2(10),
            new_target_time        TIMESTAMP,
            new_freeze_max_seconds NUMBER(10),
            new_offset_seconds     NUMBER(18),
            note                   VARCHAR2(4000),
            CONSTRAINT time_travel_audit_pk PRIMARY KEY (id)
        )]';
EXCEPTION
    WHEN OTHERS THEN
        IF SQLCODE != -955 THEN
            RAISE;
        END IF;
END;
/

BEGIN
    EXECUTE IMMEDIATE 'CREATE SEQUENCE time_travel_audit_seq START WITH 1 INCREMENT BY 1 NOCACHE';
EXCEPTION
    WHEN OTHERS THEN
        IF SQLCODE != -955 THEN
            RAISE;
        END IF;
END;
/

-- Writes an audit row and resets anchored_at whenever enabled / travel_mode / target_time /
-- freeze_max_seconds / offset_seconds appear in the SET list, even with an unchanged value: re-running
-- the same UPDATE restarts the freeze window.
CREATE OR REPLACE TRIGGER time_travel_override_audit
BEFORE INSERT OR DELETE OR UPDATE OF enabled, travel_mode, target_time, freeze_max_seconds, offset_seconds
ON time_travel_override
FOR EACH ROW
DECLARE
    v_operation VARCHAR2(10);
BEGIN
    IF DELETING THEN
        INSERT INTO time_travel_audit (
            id, operation,
            old_enabled, old_travel_mode, old_target_time, old_freeze_max_seconds, old_offset_seconds)
        VALUES (
            time_travel_audit_seq.NEXTVAL, 'DELETE',
            :OLD.enabled, :OLD.travel_mode, :OLD.target_time, :OLD.freeze_max_seconds, :OLD.offset_seconds);
    ELSE
        IF INSERTING THEN
            v_operation := 'INSERT';
        ELSE
            v_operation := 'UPDATE';
        END IF;
        :NEW.anchored_at := SYSTIMESTAMP;
        :NEW.updated_by := USER;
        INSERT INTO time_travel_audit (
            id, operation,
            old_enabled, old_travel_mode, old_target_time, old_freeze_max_seconds, old_offset_seconds,
            new_enabled, new_travel_mode, new_target_time, new_freeze_max_seconds, new_offset_seconds, note)
        VALUES (
            time_travel_audit_seq.NEXTVAL, v_operation,
            :OLD.enabled, :OLD.travel_mode, :OLD.target_time, :OLD.freeze_max_seconds, :OLD.offset_seconds,
            :NEW.enabled, :NEW.travel_mode, :NEW.target_time, :NEW.freeze_max_seconds, :NEW.offset_seconds,
            :NEW.note);
    END IF;
END;
/

-- The single configuration row, disabled by default.
INSERT INTO time_travel_override (id, enabled)
SELECT 1, 0 FROM dual
WHERE NOT EXISTS (SELECT 1 FROM time_travel_override)
/
