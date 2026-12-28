-- Add SECURITY role to role CHECK constraints
ALTER TABLE users DROP CONSTRAINT users_role_chk;
ALTER TABLE users ADD CONSTRAINT users_role_chk
    CHECK (role IN ('STUDENT', 'CLUB_LEAD', 'FACULTY', 'SECURITY', 'ADMIN'));

ALTER TABLE audit_events DROP CONSTRAINT audit_actor_role_chk;
ALTER TABLE audit_events ADD CONSTRAINT audit_actor_role_chk
    CHECK (actor_role IN ('STUDENT', 'CLUB_LEAD', 'FACULTY', 'SECURITY', 'ADMIN', 'SYSTEM'));

-- Add QR verification nonce & check-in tracking columns to bookings
ALTER TABLE bookings
    ADD COLUMN qr_nonce UUID NULL,
    ADD COLUMN checked_in_at TIMESTAMPTZ NULL,
    ADD COLUMN checked_in_by BIGINT NULL REFERENCES users (id);

CREATE INDEX bookings_qr_nonce_idx ON bookings (qr_nonce) WHERE qr_nonce IS NOT NULL;

-- Seed demo SECURITY account (password: Campus@123)
INSERT INTO users (email, password_hash, full_name, role, department)
VALUES ('security@vnrvjiet.in', '$2b$10$nxdkv.XaLyMp2Uo8L9Cew.abOMc3dS7zHd8NXi0G0YaJ78HLvvbTG', 'Vikram Singh', 'SECURITY', 'Campus Security')
ON CONFLICT ((lower(email))) DO NOTHING;
