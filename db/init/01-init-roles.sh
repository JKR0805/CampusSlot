#!/bin/sh
set -eu

MIGRATOR_PASSWORD="${CAMPUS_MIGRATOR_PASSWORD:-migrator_dev_secret}"
APP_PASSWORD="${CAMPUS_APP_PASSWORD:-app_dev_secret}"

psql -v ON_ERROR_STOP=1 \
     -v migrator_password="$MIGRATOR_PASSWORD" \
     -v app_password="$APP_PASSWORD" \
     -v target_db="$POSTGRES_DB" \
     --username "$POSTGRES_USER" \
     --dbname "$POSTGRES_DB" <<-'EOSQL'
  SELECT format('CREATE ROLE campus_migrator LOGIN PASSWORD %L', :'migrator_password')
  WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'campus_migrator')\gexec

  SELECT format('CREATE ROLE campus_app LOGIN PASSWORD %L', :'app_password')
  WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'campus_app')\gexec

  CREATE EXTENSION IF NOT EXISTS btree_gist;

  REVOKE CREATE ON SCHEMA public FROM PUBLIC;

  SELECT format('GRANT CONNECT ON DATABASE %I TO campus_migrator, campus_app', :'target_db')\gexec

  GRANT USAGE, CREATE ON SCHEMA public TO campus_migrator;
  GRANT USAGE ON SCHEMA public TO campus_app;
EOSQL
