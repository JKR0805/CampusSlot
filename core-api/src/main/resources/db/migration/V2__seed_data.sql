-- Default password for all seeded demo accounts: Campus@123
-- BCrypt ($2b$10$) hash verified compatible with Spring Security BCryptPasswordEncoder
INSERT INTO users (email, password_hash, full_name, role, department)
VALUES
    ('admin@vnrvjiet.in',    '$2b$10$nxdkv.XaLyMp2Uo8L9Cew.abOMc3dS7zHd8NXi0G0YaJ78HLvvbTG', 'Campus Admin',       'ADMIN',     'Administration'),
    ('faculty@vnrvjiet.in',  '$2b$10$nxdkv.XaLyMp2Uo8L9Cew.abOMc3dS7zHd8NXi0G0YaJ78HLvvbTG', 'Dr. Anita Sharma',   'FACULTY',   'Computer Science'),
    ('clublead@vnrvjiet.in', '$2b$10$nxdkv.XaLyMp2Uo8L9Cew.abOMc3dS7zHd8NXi0G0YaJ78HLvvbTG', 'Rohan Verma',        'CLUB_LEAD', 'Robotics Club'),
    ('student@vnrvjiet.in',  '$2b$10$nxdkv.XaLyMp2Uo8L9Cew.abOMc3dS7zHd8NXi0G0YaJ78HLvvbTG', 'Priya Nair',         'STUDENT',   'Computer Science'),
    ('student2@vnrvjiet.in', '$2b$10$nxdkv.XaLyMp2Uo8L9Cew.abOMc3dS7zHd8NXi0G0YaJ78HLvvbTG', 'Arjun Mehta',        'STUDENT',   'Electronics')
ON CONFLICT ((lower(email))) DO NOTHING;

-- Parent labs and standalone rooms
INSERT INTO resources (parent_id, code, name, resource_type, capacity, amenities)
VALUES
    (NULL, 'CSE-LAB-302', 'CSE Systems Lab 302',        'LAB',          30, ARRAY['computers', 'projector', 'air_conditioning']::text[]),
    (NULL, 'ECE-LAB-201', 'ECE Embedded Lab 201',       'LAB',          25, ARRAY['computers', 'whiteboard']::text[]),
    (NULL, 'SEM-HALL-1',  'Main Seminar Hall 1',        'SEMINAR_HALL', 120, ARRAY['projector', 'sound_system', 'air_conditioning', 'video_conferencing']::text[]),
    (NULL, 'CLASS-101',   'Lecture Classroom 101',      'CLASSROOM',    60, ARRAY['projector', 'whiteboard']::text[]),
    (NULL, 'STUDY-RM-1',  'Group Study Room 1',         'STUDY_ROOM',   6,  ARRAY['whiteboard', 'air_conditioning']::text[]),
    (NULL, 'STUDY-RM-2',  'Group Study Room 2',         'STUDY_ROOM',   6,  ARRAY['whiteboard', 'smart_board', 'air_conditioning']::text[])
ON CONFLICT (code) DO NOTHING;

-- Child lab seats for CSE-LAB-302
INSERT INTO resources (parent_id, code, name, resource_type, capacity, amenities)
SELECT lab.id, seat.code, seat.name, 'LAB_SEAT', 1, ARRAY['computers']::text[]
FROM resources lab
CROSS JOIN (VALUES
    ('CSE-LAB-302-S01', 'CSE-LAB-302 Seat 01'),
    ('CSE-LAB-302-S02', 'CSE-LAB-302 Seat 02'),
    ('CSE-LAB-302-S03', 'CSE-LAB-302 Seat 03'),
    ('CSE-LAB-302-S04', 'CSE-LAB-302 Seat 04'),
    ('CSE-LAB-302-S05', 'CSE-LAB-302 Seat 05'),
    ('CSE-LAB-302-S06', 'CSE-LAB-302 Seat 06')
) AS seat(code, name)
WHERE lab.code = 'CSE-LAB-302'
ON CONFLICT (code) DO NOTHING;

-- Child lab seats for ECE-LAB-201
INSERT INTO resources (parent_id, code, name, resource_type, capacity, amenities)
SELECT lab.id, seat.code, seat.name, 'LAB_SEAT', 1, ARRAY['computers']::text[]
FROM resources lab
CROSS JOIN (VALUES
    ('ECE-LAB-201-S01', 'ECE-LAB-201 Seat 01'),
    ('ECE-LAB-201-S02', 'ECE-LAB-201 Seat 02'),
    ('ECE-LAB-201-S03', 'ECE-LAB-201 Seat 03'),
    ('ECE-LAB-201-S04', 'ECE-LAB-201 Seat 04')
) AS seat(code, name)
WHERE lab.code = 'ECE-LAB-201'
ON CONFLICT (code) DO NOTHING;
