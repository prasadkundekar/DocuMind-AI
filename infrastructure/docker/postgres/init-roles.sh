#!/bin/bash
# Runs once, on an empty data volume. Creates least-privilege roles, schemas and pgvector.
set -euo pipefail
: "${DB_MIGRATOR_PASSWORD:?}" "${DB_BACKEND_PASSWORD:?}" "${DB_AI_PASSWORD:?}"

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
  -v db="$POSTGRES_DB" -v mpw="$DB_MIGRATOR_PASSWORD" -v bpw="$DB_BACKEND_PASSWORD" -v apw="$DB_AI_PASSWORD" <<'SQL'
CREATE ROLE documind_migrator LOGIN PASSWORD :'mpw';
CREATE ROLE documind_backend  LOGIN PASSWORD :'bpw';
CREATE ROLE documind_ai       LOGIN PASSWORD :'apw';

CREATE EXTENSION IF NOT EXISTS vector;

REVOKE ALL ON DATABASE :"db" FROM PUBLIC;
GRANT CONNECT ON DATABASE :"db" TO documind_migrator, documind_backend, documind_ai;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;

CREATE SCHEMA app    AUTHORIZATION documind_migrator;
CREATE SCHEMA ai     AUTHORIZATION documind_migrator;
CREATE SCHEMA flyway AUTHORIZATION documind_migrator;
GRANT USAGE ON SCHEMA app TO documind_backend;
GRANT USAGE ON SCHEMA ai  TO documind_ai;
SQL
