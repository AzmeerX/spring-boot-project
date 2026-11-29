-- Runs once, only when the PostgreSQL data volume is first initialised.
--
-- Creates the database used by the integration suite (TripApiIT). Keeping it in
-- the same instance means tests never touch the development database, and no
-- extra container is needed.

CREATE DATABASE raahi_test;

COMMENT ON DATABASE raahi_test IS 'Raahi integration tests (reset by TripApiIT, never used by the app)';
