-- btree_gist is created once by db/init/01-init-roles.sh (superuser).
-- Asserting IF NOT EXISTS succeeds cleanly for campus_migrator when already installed.
CREATE EXTENSION IF NOT EXISTS btree_gist;

-- 1. Users
CREATE TABLE users (
    id            BIGSERIAL PRIMARY KEY,
    email         VARCHAR(254) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    full_name     VARCHAR(120) NOT NULL,
    role          VARCHAR(32)  NOT NULL DEFAULT 'STUDENT',
    department    VARCHAR(64)  NULL,
    active        BOOLEAN      NOT NULL DEFAULT true,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT users_role_chk CHECK (role IN ('STUDENT', 'CLUB_LEAD', 'FACULTY', 'ADMIN'))
);

CREATE UNIQUE INDEX users_email_lower_uq ON users (lower(email));

-- 2. Resources (self-referencing hierarchy: LAB_SEAT -> LAB)
CREATE TABLE resources (
    id            BIGSERIAL PRIMARY KEY,
    parent_id     BIGINT       NULL,
    code          VARCHAR(32)  NOT NULL UNIQUE,
    name          VARCHAR(120) NOT NULL,
    resource_type VARCHAR(32)  NOT NULL,
    capacity      INT          NOT NULL,
    amenities     TEXT[]       NOT NULL DEFAULT '{}',
    active        BOOLEAN      NOT NULL DEFAULT true,
    parent_type   VARCHAR(32)  GENERATED ALWAYS AS (
        CASE WHEN parent_id IS NOT NULL THEN 'LAB' END
    ) STORED,
    CONSTRAINT resources_type_chk CHECK (resource_type IN ('CLASSROOM', 'SEMINAR_HALL', 'LAB', 'LAB_SEAT', 'STUDY_ROOM')),
    CONSTRAINT resources_capacity_chk CHECK (capacity > 0),
    CONSTRAINT resources_parent_presence_chk CHECK ((resource_type = 'LAB_SEAT') = (parent_id IS NOT NULL)),
    CONSTRAINT resources_seat_capacity_chk CHECK (resource_type <> 'LAB_SEAT' OR capacity = 1),
    CONSTRAINT resources_id_type_uq UNIQUE (id, resource_type),
    CONSTRAINT resources_parent_is_lab_fk FOREIGN KEY (parent_id, parent_type) REFERENCES resources (id, resource_type)
);

CREATE INDEX resources_parent_id_idx ON resources (parent_id);
CREATE INDEX resources_amenities_gin_idx ON resources USING gin (amenities);

-- 3. Bookings (sequence INCREMENT BY 50 enables Hibernate JDBC batching)
CREATE SEQUENCE bookings_id_seq START WITH 1 INCREMENT BY 50;

CREATE TABLE bookings (
    id              BIGINT      PRIMARY KEY DEFAULT nextval('bookings_id_seq'),
    resource_id     BIGINT      NOT NULL REFERENCES resources (id),
    user_id         BIGINT      NOT NULL REFERENCES users (id),
    start_time      TIMESTAMPTZ NOT NULL,
    end_time        TIMESTAMPTZ NOT NULL,
    status          VARCHAR(32) NOT NULL,
    hold_expires_at TIMESTAMPTZ NULL,
    purpose         TEXT        NULL,
    import_batch_id UUID        NULL,
    version         BIGINT      NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT bookings_status_chk CHECK (status IN (
        'HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'REJECTED',
        'CANCELLED', 'EXPIRED', 'PREEMPTED', 'ACADEMIC_BLOCK'
    )),
    CONSTRAINT bookings_time_order_chk CHECK (start_time < end_time),
    CONSTRAINT bookings_hold_expiry_chk CHECK (status <> 'HELD' OR hold_expires_at IS NOT NULL),
    CONSTRAINT no_overlapping_active_bookings EXCLUDE USING gist (
        resource_id WITH =,
        tstzrange(start_time, end_time, '[)') WITH &&
    ) WHERE (status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK'))
);

ALTER SEQUENCE bookings_id_seq OWNED BY bookings.id;

CREATE INDEX bookings_user_status_end_idx ON bookings (user_id, status, end_time);
CREATE INDEX bookings_held_expires_idx ON bookings (hold_expires_at) WHERE status = 'HELD';
CREATE INDEX bookings_pending_start_idx ON bookings (start_time) WHERE status = 'PENDING_APPROVAL';
CREATE INDEX bookings_import_batch_idx ON bookings (import_batch_id) WHERE import_batch_id IS NOT NULL;

-- 4. Idempotency keys
CREATE TABLE idempotency_keys (
    id              BIGSERIAL    PRIMARY KEY,
    user_id         BIGINT       NOT NULL REFERENCES users (id),
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash    CHAR(64)     NOT NULL,
    response_status INT          NULL,
    response_body   JSONB        NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    expires_at      TIMESTAMPTZ  NOT NULL,
    CONSTRAINT idempotency_user_key_uq UNIQUE (user_id, idempotency_key)
);

CREATE INDEX idempotency_expires_at_idx ON idempotency_keys (expires_at);

-- 5. Audit events (append-only, DB-enforced immutability)
CREATE TABLE audit_events (
    id          BIGSERIAL   PRIMARY KEY,
    booking_id  BIGINT      NULL REFERENCES bookings (id),
    actor_id    BIGINT      NULL REFERENCES users (id),
    actor_role  VARCHAR(32) NOT NULL,
    action      VARCHAR(64) NOT NULL,
    from_status VARCHAR(32) NULL,
    to_status   VARCHAR(32) NULL,
    reason      TEXT        NULL,
    metadata    JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT audit_actor_role_chk CHECK (actor_role IN ('STUDENT', 'CLUB_LEAD', 'FACULTY', 'ADMIN', 'SYSTEM'))
);

CREATE INDEX audit_events_booking_id_idx ON audit_events (booking_id, id DESC);
CREATE INDEX audit_events_actor_id_idx ON audit_events (actor_id, id DESC);
CREATE INDEX audit_events_action_id_idx ON audit_events (action, id DESC);

CREATE FUNCTION audit_events_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'audit_events is append-only' USING ERRCODE = '42501';
END $$;

CREATE TRIGGER audit_events_no_update_delete
    BEFORE UPDATE OR DELETE ON audit_events
    FOR EACH ROW EXECUTE FUNCTION audit_events_immutable();

CREATE TRIGGER audit_events_no_truncate
    BEFORE TRUNCATE ON audit_events
    FOR EACH STATEMENT EXECUTE FUNCTION audit_events_immutable();

-- 6. Refresh tokens (opaque SHA-256 hashes with rotation & reuse detection)
CREATE TABLE refresh_tokens (
    id             BIGSERIAL   PRIMARY KEY,
    user_id        BIGINT      NOT NULL REFERENCES users (id),
    token_hash     CHAR(64)    NOT NULL UNIQUE,
    expires_at     TIMESTAMPTZ NOT NULL,
    revoked_at     TIMESTAMPTZ NULL,
    replaced_by_id BIGINT      NULL REFERENCES refresh_tokens (id),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX refresh_tokens_user_id_idx ON refresh_tokens (user_id);

-- Explicit least-privilege grants for runtime role campus_app
REVOKE ALL ON ALL TABLES IN SCHEMA public FROM PUBLIC, campus_app;
REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM PUBLIC, campus_app;

GRANT SELECT, INSERT, UPDATE ON TABLE users, resources, bookings TO campus_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE idempotency_keys, refresh_tokens TO campus_app;
GRANT SELECT, INSERT ON TABLE audit_events TO campus_app;

GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO campus_app;
