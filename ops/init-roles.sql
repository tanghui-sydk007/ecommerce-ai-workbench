\getenv app_password WORKBENCH_DB_PASSWORD
\getenv migration_password POSTGRES_PASSWORD

BEGIN;
CREATE ROLE workbench LOGIN PASSWORD :'app_password';
CREATE ROLE workbench_migrator LOGIN PASSWORD :'migration_password';
-- Keep bootstrap administration local to the container after first initialization.
ALTER ROLE postgres PASSWORD NULL;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO workbench;
GRANT USAGE, CREATE ON SCHEMA public TO workbench_migrator;
-- The migration installs the trusted btree_gist extension.
GRANT CREATE ON DATABASE workbench TO workbench_migrator;
COMMIT;
