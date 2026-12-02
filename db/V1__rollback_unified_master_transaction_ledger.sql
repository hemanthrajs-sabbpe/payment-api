-- =====================================================================
-- UNEXECUTED ROLLBACK ARTIFACT (Stage C Deliverable)
-- Safe Archive Rollback: preserves all post-deployment master bills,
-- attempt chains, refund records, and admin reconciliation audits.
-- Legacy JAR (ddl-auto=validate) ignores _archive_* tables cleanly.
-- =====================================================================

-- Pre-rollback steps (shell on UAT 192.168.1.10):
--   1. sudo systemctl stop payment-api-backend.service
--   2. mysqldump -h 192.168.1.10 -P 8306 -u <db_user> -p --single-transaction --routines --triggers payment_db > /home/sabbpedepuser/payment-api-deployment/backups/payment_db_pre_rollback.sql

RENAME TABLE
  `legacy_reconciliation_audit` TO `_archive_legacy_reconciliation_audit`,
  `payment_refunds`             TO `_archive_payment_refunds`,
  `payment_attempts`            TO `_archive_payment_attempts`,
  `master_transactions`         TO `_archive_master_transactions`;

-- Post-rollback steps (shell on UAT 192.168.1.10):
--   1. cp /home/sabbpedepuser/payment-api-deployment/backups/payment-api-0.0.1-SNAPSHOT.jar.bak-<ts> /home/sabbpedepuser/payment-api-deployment/backend/payment-api-0.0.1-SNAPSHOT.jar
--   2. Restore frontend/dist from /home/sabbpedepuser/payment-api-deployment/backups/frontend.bak-<ts>/dist (preserving server.cjs)
--   3. sudo systemctl start payment-api-backend.service
--   4. sudo systemctl restart payment-api-frontend.service
--   5. Only DROP _archive_* tables after explicit post-incident confirmation.
