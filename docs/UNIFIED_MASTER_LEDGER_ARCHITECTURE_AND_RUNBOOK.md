# Unified Master Transaction Ledger — Architecture, Migration & Deployment Runbook

**Project:** Payment API (`payment-api-complete`)  
**Database:** MariaDB `11.4.13` (`payment_db`)  
**Backend:** Spring Boot `4.0.8` / Java `21`  
**Frontend:** React + Vite SPA (`frontend/`)

---

## 1. Architecture Overview

Every customer bill/order maps to **exactly one** `MasterTransaction` (`master_transactions`) regardless of payment gateway, payment method, retries, QR regeneration, or split participants.

- **Standalone bills:** `transaction_mode = 'STANDALONE'`, `split_id = NULL`.
- **Split bills:** `transaction_mode = 'SPLIT'`, linked `1:1` (`UNIQUE FK`) to `payment_splits.id`. Existing `payment_splits` and `payment_split_allocations` remain the split configuration and participant allocation tables.
- **Immutable Attempt History (`payment_attempts`):** Linked `1:1` (`UNIQUE FK`) to `payments.id`. Every initiation, retry, or QR/link regeneration inserts a new `payments` row and a new `payment_attempts` row with:
  - Globally sequential `attempt_number` (`1..N`) per `master_transaction_id`
  - Scoped `parent_attempt_id` (per `(master_transaction_id, allocation_id)` for splits, or per `master_transaction_id` for standalone)
  - Preserved `payments.master_transaction_id` strictly for external SabbPe Gateway references (copied read-only to `payment_attempts.provider_master_ref`).
- **Idempotent Verified Refunds (`payment_refunds`):** Attempt-specific verified refunds deduplicated by `UNIQUE(payment_attempt_id, provider_refund_ref)`.
- **Legacy Ownership Audit (`legacy_reconciliation_audit`):** Unverified legacy payments remain `LEGACY_UNASSIGNED` (`created_by_user_id = NULL`, `organization_id = NULL`), hidden from ordinary user queries until an authorized admin reconciles them via `/api/admin/legacy-transactions/**`.

---

## 2. Database ER Diagram

```mermaid
erDiagram
    users ||--o{ master_transactions : "created_by_user_id / reconciled_by_user_id"
    organizations ||--o{ master_transactions : "organization_id"
    business_branches ||--o{ master_transactions : "branch_id"
    payment_splits |o--o| master_transactions : "split_id (1:1)"
    master_transactions ||--|{ payment_attempts : "master_transaction_id (1:N)"
    payment_split_allocations |o--o{ payment_attempts : "allocation_id"
    payments ||--|| payment_attempts : "payment_id (1:1)"
    payment_attempts ||--o{ payment_refunds : "payment_attempt_id"
    master_transactions ||--o{ legacy_reconciliation_audit : "master_transaction_id"
```

---

## 3. Master Transaction & Payment Attempt Lifecycles

### Master Transaction States
- `CREATED` -> `PENDING` -> `PARTIALLY_PAID` -> `PAID` (split requires `net_paid_amount == bill_amount`, all allocations `SUCCESS`, and `sum(allocation_amount) == bill_amount`)
- `OVERPAID` (`net_paid_amount > bill_amount`, explicitly surfaced via `overpaid_amount` without `LEAST()`)
- `PARTIALLY_REFUNDED` / `REFUNDED` (refunded amounts never count as newly collected)
- `FAILED` / `CANCELLED` / `EXPIRED`

### Payment Attempt States
- `INITIATED` -> `INITIATION_FAILED` | `PENDING`
- `PENDING` -> `SUCCESS` | `FAILED` | `CANCELLED` | `TIMEOUT` | `EXPIRED` | `SUPERSEDED`
- `SUCCESS` -> `PARTIALLY_REFUNDED` | `REFUNDED`

---

## 4. Payment & Retry Flows

1. **Normal Gateways (SabbPe Gateway QR, SabbPe PBL, Easebuzz):**
   - Frontend supplies optional `masterTransactionId`, `originalOrderRef`, and `idempotencyKey`.
   - Backend resolves or creates 1 `MasterTransaction` (`owner_scope_key` = `ORG:<orgId>` or `USER:<userId>`), reserves `attempt_number` under `MasterTransaction` `PESSIMISTIC_WRITE` lock, calls gateway outside DB lock, and records `PENDING` or `INITIATION_FAILED`.
   - Retries or method switches (including `POST /api/payments/easebuzz/regenerate/{paymentId}`, `POST /api/sabbpe/payments/regenerate`, and `POST /api/master-transactions/{id}/retry`) attach a new `PaymentAttempt` to the **same** `MasterTransaction` after verifying any prior open `PENDING` PBL payment is not already `SUCCESS`/`REFUNDED`.
2. **Split Payments & QR Simulator:**
   - Split creation calls `MasterTransactionService.ensureMasterForSplit`.
   - Each participant allocation may pay via Easebuzz (`SPLIT-{splitId}-ALLOC-{allocId}-ATT-{n}`), SabbPe PBL, SabbPe Gateway QR, or QR Simulator (`SIM-ORD-...`).
   - Retrying updates `payment_split_allocations.payment_id` to the latest attempt while `payment_attempts` retains all historical attempts.
3. **Callbacks, Verification & Canonical Lock Hierarchy:**
   - All mutating handlers acquire `PESSIMISTIC_WRITE` in order: `MasterTransaction -> PaymentSplit -> PaymentSplitAllocation -> SplitSession -> PaymentAttempt -> Payment`.
   - `POST /api/sabbpe/gateway/callback` preserves `SabbPeGatewayCallbackRequest` JSON fields, verifies amount (`BigDecimal` scale 2) + server status via `SabbPeStatusService` when `pbl_order_ref` exists, and leaves `PENDING` (`202` / `503`) if verification is unavailable.

---

## 5. API Endpoints Summary

| Method & Path | Auth | Purpose |
|---|---|---|
| `POST /api/master-transactions` | JWT | Idempotently create/retrieve standalone master bill |
| `GET /api/master-transactions` | JWT | Paginated, filtered unified ledger (user/org scoped; excludes `LEGACY_UNASSIGNED`) |
| `GET /api/master-transactions/{idOrRef}` | JWT | Master bill summary, split allocations, chronological attempt history |
| `POST /api/master-transactions/{idOrRef}/retry` | JWT | Retry or switch gateway on same master transaction |
| `POST /api/payments/easebuzz/regenerate/{paymentId}` | JWT | Regenerate Easebuzz checkout on same master transaction |
| `GET /api/payments/{id}` | JWT or HMAC `receiptToken` | Secured receipt lookup (`easebuzzCallback` appends `?token=...`) |
| `GET /api/admin/legacy-transactions` | Admin allowlist (`app.admin.usernames`) | List `LEGACY_UNASSIGNED` records |
| `POST /api/admin/legacy-transactions/{masterId}/assign-owner` | Admin allowlist | Assign verified owner + write `legacy_reconciliation_audit` |

---

## 6. Stage E — UAT Deployment Preparation & Rollback Runbook (Not Executed)

### Step 1: Pre-Migration Backups on UAT (`192.168.1.10`)
```bash
mkdir -p /home/sabbpedepuser/payment-api-deployment/backups
TS=$(date +%F_%H%M%S)

# 1a. Backup payment_db ONLY
mysqldump -h 192.168.1.10 -P 8306 -u <db_user> -p --single-transaction --routines --triggers payment_db \
  > /home/sabbpedepuser/payment-api-deployment/backups/payment_db_pre_master_ledger_${TS}.sql

# 1b. Backup current Payment API JAR & frontend directory
cp /home/sabbpedepuser/payment-api-deployment/backend/payment-api-0.0.1-SNAPSHOT.jar \
   /home/sabbpedepuser/payment-api-deployment/backups/payment-api-0.0.1-SNAPSHOT.jar.bak-${TS}
cp -r /home/sabbpedepuser/payment-api-deployment/frontend \
   /home/sabbpedepuser/payment-api-deployment/backups/frontend.bak-${TS}
```

### Step 2: Stop Only Payment API Backend Before Migration
```bash
sudo systemctl stop payment-api-backend.service
```
*(Do NOT touch PM2, MariaDB, or any other UAT service.)*

### Step 3: Execute Forward Migration SQL (`db/V1__unified_master_transaction_ledger.sql`)
```bash
mysql -h 192.168.1.10 -P 8306 -u <db_user> -p payment_db < V1__unified_master_transaction_ledger.sql
```
**Post-Migration Verification Queries (Read-Only):**
```sql
SELECT record_source, ownership_status, COUNT(*) FROM master_transactions GROUP BY record_source, ownership_status;
SELECT record_source, status, COUNT(*) FROM payment_attempts GROUP BY record_source, status;
-- Confirm 0 unmapped valid payments:
SELECT COUNT(*) AS unmapped_payments FROM payments p LEFT JOIN payment_attempts pa ON pa.payment_id = p.id WHERE pa.id IS NULL;
-- Confirm Payment 541 / Allocation 271 preserved untouched:
SELECT p.id, p.status, a.id AS alloc_id, a.status AS alloc_status, a.paid_amount
FROM payments p JOIN payment_split_allocations a ON a.payment_id = p.id WHERE p.id = 541;
```

### Step 4: Build & Deploy Payment API Only (Stage F — After Explicit Approval)
1. Local JAR build: `.\mvnw.cmd package -DskipTests`
2. Local frontend build: `cd frontend && npm run build`
3. Copy approved backend JAR to UAT backend directory:
   ```bash
   scp target/payment-api-0.0.1-SNAPSHOT.jar \
     sabbpedepuser@192.168.1.10:/home/sabbpedepuser/payment-api-deployment/backend/payment-api-0.0.1-SNAPSHOT.jar
   ```
4. Deploy `frontend/dist` while preserving `server.cjs`, `package.json`, and `node_modules`:
   ```bash
   rsync -av --delete frontend/dist/ \
     sabbpedepuser@192.168.1.10:/home/sabbpedepuser/payment-api-deployment/frontend/dist/
   ```
5. Keep `app.admin.usernames` unset unless explicitly approved.
6. Restart **only** Payment API services:
   ```bash
   sudo systemctl start payment-api-backend.service
   sudo systemctl restart payment-api-frontend.service
   systemctl status payment-api-backend.service payment-api-frontend.service --no-pager
   ```
7. Confirm `pm2 list` is unchanged (`0` restarts on all 7 PM2 apps) and verify `http://192.168.1.10:8080/v3/api-docs` and `http://192.168.1.10:5173/`.

### Step 5: Safe Rollback Procedure (Preserving Post-Deployment Data)
```bash
sudo systemctl stop payment-api-backend.service
mysqldump -h 192.168.1.10 -P 8306 -u <db_user> -p --single-transaction --routines --triggers payment_db \
  > /home/sabbpedepuser/payment-api-deployment/backups/payment_db_pre_rollback_$(date +%F_%H%M%S).sql
mysql -h 192.168.1.10 -P 8306 -u <db_user> -p payment_db < V1__rollback_unified_master_transaction_ledger.sql

# Restore backed-up JAR and frontend/dist (preserving server.cjs):
cp /home/sabbpedepuser/payment-api-deployment/backups/payment-api-0.0.1-SNAPSHOT.jar.bak-<TS> \
   /home/sabbpedepuser/payment-api-deployment/backend/payment-api-0.0.1-SNAPSHOT.jar
rm -rf /home/sabbpedepuser/payment-api-deployment/frontend/dist
cp -r /home/sabbpedepuser/payment-api-deployment/backups/frontend.bak-<TS>/dist \
   /home/sabbpedepuser/payment-api-deployment/frontend/dist

sudo systemctl start payment-api-backend.service
sudo systemctl restart payment-api-frontend.service
```

### Step 6: Migration Interruption & Recovery Behavior
- **DDL Phase (`CREATE TABLE IF NOT EXISTS`):** MariaDB auto-commits each `CREATE TABLE`. If interrupted mid-DDL, re-running `V1__unified_master_transaction_ledger.sql` is safe because all four tables use `CREATE TABLE IF NOT EXISTS`.
- **DML Backfill Phase (`START TRANSACTION; ... COMMIT;`):** Steps A–E execute inside a single explicit InnoDB transaction. If interrupted or if any `CHECK`/FK constraint fails before `COMMIT`, MariaDB rolls back all partial `INSERT`s automatically. Every `INSERT` also carries `NOT EXISTS` idempotency guards, so re-running `V1__unified_master_transaction_ledger.sql` after fixing any issue is safe and non-duplicating.
