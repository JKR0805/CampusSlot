-- V4: realistic campus roles (CLUB_REP, LAB_INCHARGE), STUDY_ROOM removal,
-- lab in-charge assignment, door lock status, check-out (COMPLETED), maintenance blocks,
-- organizer labels, and per-session refresh token families.

-- ---------------------------------------------------------------------------
-- 1. Roles
-- ---------------------------------------------------------------------------
ALTER TABLE users DROP CONSTRAINT users_role_chk;

UPDATE users
SET email = 'roboticsclub@vnrvjiet.in',
    full_name = 'Robotics Club',
    department = 'Student Clubs'
WHERE lower(email) = 'clublead@vnrvjiet.in'
  AND NOT EXISTS (SELECT 1 FROM users u2 WHERE lower(u2.email) = 'roboticsclub@vnrvjiet.in');

UPDATE users SET role = 'CLUB_REP' WHERE role = 'CLUB_LEAD';

ALTER TABLE users ADD CONSTRAINT users_role_chk
    CHECK (role IN ('STUDENT', 'CLUB_REP', 'FACULTY', 'LAB_INCHARGE', 'SECURITY', 'ADMIN'));

-- Default password for seeded demo accounts: Campus@123
INSERT INTO users (email, password_hash, full_name, role, department)
VALUES
    ('roboticsclub@vnrvjiet.in',  '$2b$10$nxdkv.XaLyMp2Uo8L9Cew.abOMc3dS7zHd8NXi0G0YaJ78HLvvbTG', 'Robotics Club',  'CLUB_REP',     'Student Clubs'),
    ('cselabincharge@vnrvjiet.in', '$2b$10$nxdkv.XaLyMp2Uo8L9Cew.abOMc3dS7zHd8NXi0G0YaJ78HLvvbTG', 'Suresh Reddy',   'LAB_INCHARGE', 'Computer Science'),
    ('ecelabincharge@vnrvjiet.in', '$2b$10$nxdkv.XaLyMp2Uo8L9Cew.abOMc3dS7zHd8NXi0G0YaJ78HLvvbTG', 'Kavitha Rao',    'LAB_INCHARGE', 'Electronics')
ON CONFLICT ((lower(email))) DO NOTHING;

-- audit_events is append-only: only widen the allowed actor roles (historical CLUB_LEAD rows stay valid)
ALTER TABLE audit_events DROP CONSTRAINT audit_actor_role_chk;
ALTER TABLE audit_events ADD CONSTRAINT audit_actor_role_chk
    CHECK (actor_role IN ('STUDENT', 'CLUB_LEAD', 'CLUB_REP', 'FACULTY', 'LAB_INCHARGE', 'SECURITY', 'ADMIN', 'SYSTEM'));

-- ---------------------------------------------------------------------------
-- 2. Resources: drop STUDY_ROOM, add lab in-charge and door lock status
-- ---------------------------------------------------------------------------
ALTER TABLE resources DROP CONSTRAINT resources_type_chk;

UPDATE resources
SET code = 'CLASS-102', name = 'Tutorial Classroom 102', resource_type = 'CLASSROOM', capacity = 30
WHERE code = 'STUDY-RM-1'
  AND NOT EXISTS (SELECT 1 FROM resources r2 WHERE r2.code = 'CLASS-102');

UPDATE resources
SET code = 'CLASS-103', name = 'Tutorial Classroom 103', resource_type = 'CLASSROOM', capacity = 30
WHERE code = 'STUDY-RM-2'
  AND NOT EXISTS (SELECT 1 FROM resources r2 WHERE r2.code = 'CLASS-103');

UPDATE resources SET resource_type = 'CLASSROOM' WHERE resource_type = 'STUDY_ROOM';

ALTER TABLE resources ADD CONSTRAINT resources_type_chk
    CHECK (resource_type IN ('CLASSROOM', 'SEMINAR_HALL', 'LAB', 'LAB_SEAT'));

ALTER TABLE resources
    ADD COLUMN incharge_user_id BIGINT      NULL REFERENCES users (id),
    ADD COLUMN lock_status      VARCHAR(16) NOT NULL DEFAULT 'LOCKED',
    ADD COLUMN lock_updated_at  TIMESTAMPTZ NULL,
    ADD COLUMN lock_updated_by  BIGINT      NULL REFERENCES users (id);

ALTER TABLE resources ADD CONSTRAINT resources_lock_status_chk CHECK (lock_status IN ('LOCKED', 'UNLOCKED'));
ALTER TABLE resources ADD CONSTRAINT resources_incharge_only_lab_chk
    CHECK (resource_type = 'LAB' OR incharge_user_id IS NULL);

UPDATE resources
SET incharge_user_id = (SELECT id FROM users WHERE lower(email) = 'cselabincharge@vnrvjiet.in')
WHERE code = 'CSE-LAB-302';

UPDATE resources
SET incharge_user_id = (SELECT id FROM users WHERE lower(email) = 'ecelabincharge@vnrvjiet.in')
WHERE code = 'ECE-LAB-201';

CREATE INDEX resources_incharge_idx ON resources (incharge_user_id) WHERE incharge_user_id IS NOT NULL;

-- ---------------------------------------------------------------------------
-- 3. Bookings: COMPLETED (check-out), MAINTENANCE_BLOCK, organizer labels
-- ---------------------------------------------------------------------------
ALTER TABLE bookings DROP CONSTRAINT bookings_status_chk;
ALTER TABLE bookings ADD CONSTRAINT bookings_status_chk CHECK (status IN (
    'HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'COMPLETED', 'REJECTED',
    'CANCELLED', 'EXPIRED', 'PREEMPTED', 'ACADEMIC_BLOCK', 'MAINTENANCE_BLOCK'
));

ALTER TABLE bookings
    ADD COLUMN checked_out_at  TIMESTAMPTZ  NULL,
    ADD COLUMN checked_out_by  BIGINT       NULL REFERENCES users (id),
    ADD COLUMN organizer_label VARCHAR(160) NULL;

UPDATE bookings
SET organizer_label = 'Class: ' || COALESCE(purpose, 'Academic')
WHERE status = 'ACADEMIC_BLOCK' AND organizer_label IS NULL;

-- COMPLETED (checked out early) is intentionally NOT in the exclusion predicate: it releases the slot.
ALTER TABLE bookings DROP CONSTRAINT no_overlapping_active_bookings;
ALTER TABLE bookings ADD CONSTRAINT no_overlapping_active_bookings EXCLUDE USING gist (
    resource_id WITH =,
    tstzrange(start_time, end_time, '[)') WITH &&
) WHERE (status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK', 'MAINTENANCE_BLOCK'));

-- ---------------------------------------------------------------------------
-- 4. Refresh token families (shared club accounts keep independent sessions)
-- ---------------------------------------------------------------------------
ALTER TABLE refresh_tokens ADD COLUMN family_id UUID NULL;
UPDATE refresh_tokens SET family_id = gen_random_uuid() WHERE family_id IS NULL;
ALTER TABLE refresh_tokens ALTER COLUMN family_id SET NOT NULL;
CREATE INDEX refresh_tokens_family_id_idx ON refresh_tokens (family_id);
