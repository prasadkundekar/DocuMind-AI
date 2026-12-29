-- Every table the migrator creates later inherits these grants.
ALTER DEFAULT PRIVILEGES IN SCHEMA app GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO documind_backend;
ALTER DEFAULT PRIVILEGES IN SCHEMA app GRANT USAGE, SELECT ON SEQUENCES TO documind_backend;
ALTER DEFAULT PRIVILEGES IN SCHEMA ai  GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO documind_ai;
ALTER DEFAULT PRIVILEGES IN SCHEMA ai  GRANT USAGE, SELECT ON SEQUENCES TO documind_ai;

-- One marker table per schema: readiness checks read it to prove migrations and grants are in place.
CREATE TABLE app.system_metadata (key text PRIMARY KEY, value text NOT NULL);
CREATE TABLE ai.system_metadata  (key text PRIMARY KEY, value text NOT NULL);
INSERT INTO app.system_metadata VALUES ('foundation', '1');
INSERT INTO ai.system_metadata  VALUES ('foundation', '1');
REVOKE INSERT, UPDATE, DELETE ON app.system_metadata FROM documind_backend;
REVOKE INSERT, UPDATE, DELETE ON ai.system_metadata  FROM documind_ai;
