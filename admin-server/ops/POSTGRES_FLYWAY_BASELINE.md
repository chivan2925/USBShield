# USBShield PostgreSQL and Flyway

For P1, use a fresh PostgreSQL database. V3 refuses to migrate a V1/V2 schema containing endpoint, device, event or whitelist rows. Keep the existing database and verified backup until the ownership mapping and cutover are approved. The historical V1/V2 adoption procedure below requires an artifact built from the V1/V2 code.

## Historical V1/V2 adoption

This historical procedure applies only to an unversioned application database formerly maintained with Hibernate `ddl-auto=update`. Its one-time baseline command requires a V1/V2-era JAR. Use the current startup path below for an empty or versioned database.

## Safety requirements

1. Stop every Admin Server process connected to this application database. Take a **verified, restorable backup** of both database structure and data first. Apply this procedure only to the verified application database.
2. Open the **application** PostgreSQL database in IntelliJ Database. Run this **read-only** preflight query and verify the output:

   ```sql
   SELECT current_database() AS db, current_schema() AS schema,
     (SELECT COUNT(*) FROM information_schema.tables
       WHERE table_schema='public' AND table_type='BASE TABLE'
         AND table_name IN ('admin_users','endpoints','usb_devices','usb_events',
                            'endpoint_whitelist_entries')) AS expected_app_tables,
     (SELECT COUNT(*) FROM information_schema.tables
       WHERE table_schema='public' AND table_type='BASE TABLE') AS total_public_tables,
     to_regclass('public.flyway_schema_history') AS existing_flyway_history;
   ```

   Continue only if `db=usbshield`, `schema=public`, `expected_app_tables=5`, `total_public_tables=5`, and `existing_flyway_history` is NULL. If any is different, stop and review the schema: do **not** force baseline.
3. Build the historical Admin Server JAR whose migration set stops at V2. Set `USBSHIELD_DB_USERNAME`, `USBSHIELD_DB_PASSWORD`, `USBSHIELD_DB_HOST`, `USBSHIELD_DB_PORT`, and `USBSHIELD_DB_NAME=usbshield` for the application database. Keep its credentials out of command-line arguments and Git.
4. Run the following **one-time** command from the repository root (PowerShell):

   ```powershell
   java -jar admin-server/target/usbshield-admin-server.jar `
     --spring.main.web-application-type=none `
     --spring.flyway.baseline-on-migrate=true `
     --spring.flyway.baseline-version=1 `
     --spring.jpa.hibernate.ddl-auto=validate
   ```

   This explicitly marks V1 as the existing baseline, applies V2 to add any missing Phase 1 columns, and makes Hibernate validate the resulting schema. **Do not persist** `baseline-on-migrate=true` in any YML/environment variable. No destructive SQL is expected from these migrations. The command may require restarting/terminating the no-web Java process after it finishes its log messages.
5. Verify migration history in the **application** database:

   ```sql
   SELECT installed_rank, version, description, type, success
   FROM public.flyway_schema_history ORDER BY installed_rank;
   ```

   Expected: successful V1 `BASELINE` and V2 `SQL` (or equivalent history descriptions depending on Flyway version). Verify the Admin Server starts normally afterward **without** baseline-on-migrate and keeps the existing endpoints, users, devices, events and whitelist records.

## Fresh database

On a fresh PostgreSQL database, the current Central runs Flyway V1–V11, then Hibernate validates the schema. V1–V6 establish tables, identity, workspace boundaries, observation windows, Revoke obligations and policy audit. V8 adds policy command receipts, V9 adds Admin action outcomes, and V11 associates each confirmed Revoke event with its obligation. The historical V7 migration remains for Flyway validation and V10 drops its tables. Keep `spring.flyway.baseline-on-migrate=false` and `spring.jpa.hibernate.ddl-auto=validate`.

## Upgrade to the current V11 schema

Stop older Central writers. Verify the configured database and take a restorable backup before applying pending migrations. V10 drops the retired pilot tables and their data. V11 keeps existing USB events and adds a nullable link with a uniqueness constraint for future Revoke confirmations. Rehearse the upgrade on an isolated copy and check history and the retained workspace, endpoint, event and audit data. The Windows installer supports fresh installation. A database upgrade needs its own maintenance and rollback plan. [Developer guide](../../docs/DEVELOPER_GUIDE.md#bảo-trì-và-chẩn-đoán)

## Upgrade an existing V5 database to V6

Back up the database and stop earlier Central writers before deploying V6. V6 preserves valid data and validates existing policy versions, Revoke relationships and enforcement receipts during migration. If Flyway reports invalid rows, inspect and resolve the reported constraint before retrying. Use a V6-capable writer to keep policy mutations and audit history in one transaction. Historic audit rows created before V6 have no stored username snapshot.

## Upgrade an existing V3 database to V4

Back up the V3 database and stop all pre-V4 Central processes before starting the V4 build. From that point, run only Central builds that maintain the V4 whitelist and Revoke obligation together. Select a V4-compatible build for rollback and preserve the Revoke v1 policy response for Agents that have already saved that contract. A pre-V4 writer can enable a HASH while leaving its Revoke obligation active. The Agent rejects the resulting contradictory policy snapshot.

For enforcement reporting, deploy a V5-capable Central before the reporting Agent. Use a build that supports the V5 report contract for rollback when the fleet relies on enforcement results.

## Why V1 + V2

Some installations were started after Phase 1 (new columns already present), others were not. V2 uses guarded `ADD COLUMN IF NOT EXISTS` and backfills missing `credential_version` to zero; it handles both cases. Flyway doesn't infer or repair arbitrary schema drift; Hibernate `validate` is a separate runtime compatibility check. Always back up before changing an existing database.

## Test databases

- Java integration tests: `usbshield_test`, role `usbshield_test`, random schema `usbshield_it_*` **per test class**, cleaned at the end of that class.
- The test role needs `CREATE` on the dedicated test database. Tests verify database and role. If a test process is terminated abruptly, verify ownership and process status before removing a leftover test schema.
