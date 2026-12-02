-- =====================================================================
-- UNEXECUTED FORWARD MIGRATION ARTIFACT (Stage C Deliverable)
-- Unified Master Transaction Ledger for payment_db (MariaDB 11.4.13)
-- DO NOT EXECUTE WITHOUT STAGE F APPROVAL AND PRE-MIGRATION BACKUP.
--
-- Guarantees:
--  1. Preserves payments.master_transaction_id untouched (external ref).
--  2. Preserves payment_splits & payment_split_allocations untouched.
--  3. Does NOT modify organizations or users.
--  4. Preserves Payment 541 (FAILED) and Allocation 271 (PENDING, 0.00 paid).
--  5. Links historical Easebuzz split attempts (439, 483, 494) ONLY after
--     strict deterministic split + allocation + amount validation, without
--     overwriting allocation.payment_id or inventing timestamps/parent links.
--  6. Marks unverified standalone legacy records LEGACY_UNASSIGNED (NULL owner).
-- =====================================================================

-- 1. Create master_transactions
CREATE TABLE IF NOT EXISTS `master_transactions` (
  `id` BIGINT(20) NOT NULL AUTO_INCREMENT,
  `master_ref` VARCHAR(64) NOT NULL,
  `owner_scope_key` VARCHAR(100) NOT NULL,
  `original_order_ref` VARCHAR(128) DEFAULT NULL,
  `idempotency_key` VARCHAR(128) DEFAULT NULL,
  `transaction_mode` VARCHAR(20) NOT NULL,
  `split_id` BIGINT(20) DEFAULT NULL,
  `created_by_user_id` BIGINT(20) DEFAULT NULL,
  `organization_id` VARCHAR(64) DEFAULT NULL,
  `branch_id` BIGINT(20) DEFAULT NULL,
  `ownership_status` VARCHAR(30) NOT NULL DEFAULT 'ASSIGNED',
  `reconciled_by_user_id` BIGINT(20) DEFAULT NULL,
  `reconciled_at` DATETIME(6) DEFAULT NULL,
  `reconciliation_note` VARCHAR(500) DEFAULT NULL,
  `customer_name` VARCHAR(255) DEFAULT NULL,
  `customer_email` VARCHAR(150) DEFAULT NULL,
  `customer_phone` VARCHAR(30) DEFAULT NULL,
  `bill_amount` DECIMAL(12,2) NOT NULL,
  `currency_code` VARCHAR(3) NOT NULL DEFAULT 'INR',
  `paid_amount` DECIMAL(12,2) NOT NULL DEFAULT 0.00,
  `refunded_amount` DECIMAL(12,2) NOT NULL DEFAULT 0.00,
  `net_paid_amount` DECIMAL(12,2) NOT NULL DEFAULT 0.00,
  `remaining_amount` DECIMAL(12,2) NOT NULL,
  `overpaid_amount` DECIMAL(12,2) NOT NULL DEFAULT 0.00,
  `status` VARCHAR(30) NOT NULL DEFAULT 'CREATED',
  `payment_method_summary` VARCHAR(255) DEFAULT NULL,
  `record_source` VARCHAR(30) NOT NULL DEFAULT 'RUNTIME',
  `business_created_at` DATETIME(6) DEFAULT NULL,
  `version` BIGINT(20) NOT NULL DEFAULT 0,
  `created_at` DATETIME(6) NOT NULL,
  `updated_at` DATETIME(6) NOT NULL,
  `completed_at` DATETIME(6) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_master_tx_ref` (`master_ref`),
  UNIQUE KEY `uk_master_tx_scope_idempotency` (`owner_scope_key`, `idempotency_key`),
  UNIQUE KEY `uk_master_tx_scope_order_ref` (`owner_scope_key`, `original_order_ref`),
  UNIQUE KEY `uk_master_tx_split_id` (`split_id`),
  KEY `idx_master_tx_owner_status_created` (`ownership_status`, `created_by_user_id`, `status`, `created_at`),
  KEY `idx_master_tx_org_status_created` (`ownership_status`, `organization_id`, `status`, `created_at`),
  KEY `idx_master_tx_mode_created` (`transaction_mode`, `created_at`),
  KEY `idx_master_tx_customer_name` (`customer_name`(100)),
  CONSTRAINT `fk_master_tx_split` FOREIGN KEY (`split_id`) REFERENCES `payment_splits` (`id`),
  CONSTRAINT `fk_master_tx_creator` FOREIGN KEY (`created_by_user_id`) REFERENCES `users` (`id`),
  CONSTRAINT `fk_master_tx_org` FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`organization_id`),
  CONSTRAINT `fk_master_tx_branch` FOREIGN KEY (`branch_id`) REFERENCES `business_branches` (`id`),
  CONSTRAINT `fk_master_tx_reconciler` FOREIGN KEY (`reconciled_by_user_id`) REFERENCES `users` (`id`),
  CONSTRAINT `chk_master_tx_mode` CHECK (`transaction_mode` IN ('STANDALONE', 'SPLIT')),
  CONSTRAINT `chk_master_tx_ownership` CHECK (`ownership_status` IN ('ASSIGNED', 'LEGACY_UNASSIGNED', 'RECONCILED')),
  CONSTRAINT `chk_master_tx_amounts` CHECK (
    `bill_amount` > 0
    AND `paid_amount` >= 0
    AND `refunded_amount` >= 0
    AND `refunded_amount` <= `paid_amount`
    AND `net_paid_amount` = (`paid_amount` - `refunded_amount`)
    AND `remaining_amount` >= 0
    AND `overpaid_amount` >= 0
  ),
  CONSTRAINT `chk_master_tx_status` CHECK (`status` IN (
    'CREATED', 'PENDING', 'PARTIALLY_PAID', 'PAID', 'OVERPAID',
    'FAILED', 'CANCELLED', 'EXPIRED', 'PARTIALLY_REFUNDED', 'REFUNDED'
  ))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_uca1400_ai_ci;

-- 2. Create payment_attempts
CREATE TABLE IF NOT EXISTS `payment_attempts` (
  `id` BIGINT(20) NOT NULL AUTO_INCREMENT,
  `master_transaction_id` BIGINT(20) NOT NULL,
  `allocation_id` BIGINT(20) DEFAULT NULL,
  `payment_id` BIGINT(20) NOT NULL,
  `parent_attempt_id` BIGINT(20) DEFAULT NULL,
  `attempt_number` INT(11) NOT NULL,
  `gateway_provider` VARCHAR(50) DEFAULT NULL,
  `payment_method` VARCHAR(50) DEFAULT NULL,
  `attempt_amount` DECIMAL(12,2) NOT NULL,
  `refunded_amount` DECIMAL(12,2) NOT NULL DEFAULT 0.00,
  `status` VARCHAR(30) NOT NULL,
  `merchant_order_ref` VARCHAR(255) DEFAULT NULL,
  `provider_transaction_ref` VARCHAR(255) DEFAULT NULL,
  `provider_master_ref` VARCHAR(255) DEFAULT NULL,
  `failure_reason` VARCHAR(500) DEFAULT NULL,
  `record_source` VARCHAR(30) NOT NULL DEFAULT 'RUNTIME',
  `initiated_at` DATETIME(6) DEFAULT NULL,
  `completed_at` DATETIME(6) DEFAULT NULL,
  `expires_at` DATETIME(6) DEFAULT NULL,
  `created_at` DATETIME(6) NOT NULL,
  `updated_at` DATETIME(6) NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_attempt_payment_id` (`payment_id`),
  UNIQUE KEY `uk_attempt_master_seq` (`master_transaction_id`, `attempt_number`),
  KEY `idx_attempt_master_initiated` (`master_transaction_id`, `initiated_at`),
  KEY `idx_attempt_allocation_seq` (`allocation_id`, `attempt_number`),
  KEY `idx_attempt_parent` (`parent_attempt_id`),
  KEY `idx_attempt_status_provider` (`status`, `gateway_provider`),
  KEY `idx_attempt_merchant_ref` (`merchant_order_ref`),
  KEY `idx_attempt_provider_refs` (`provider_transaction_ref`, `provider_master_ref`),
  CONSTRAINT `fk_attempt_master_tx` FOREIGN KEY (`master_transaction_id`) REFERENCES `master_transactions` (`id`),
  CONSTRAINT `fk_attempt_allocation` FOREIGN KEY (`allocation_id`) REFERENCES `payment_split_allocations` (`id`),
  CONSTRAINT `fk_attempt_payment` FOREIGN KEY (`payment_id`) REFERENCES `payments` (`id`),
  CONSTRAINT `fk_attempt_parent` FOREIGN KEY (`parent_attempt_id`) REFERENCES `payment_attempts` (`id`),
  CONSTRAINT `chk_attempt_amount` CHECK (`attempt_amount` > 0 AND `refunded_amount` >= 0 AND `refunded_amount` <= `attempt_amount`),
  CONSTRAINT `chk_attempt_status` CHECK (`status` IN (
    'INITIATED', 'INITIATION_FAILED', 'PENDING', 'SUCCESS',
    'FAILED', 'CANCELLED', 'TIMEOUT', 'EXPIRED', 'SUPERSEDED',
    'PARTIALLY_REFUNDED', 'REFUNDED'
  ))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_uca1400_ai_ci;

-- 3. Create payment_refunds (idempotent, attempt-specific verified refunds)
CREATE TABLE IF NOT EXISTS `payment_refunds` (
  `id` BIGINT(20) NOT NULL AUTO_INCREMENT,
  `master_transaction_id` BIGINT(20) NOT NULL,
  `payment_attempt_id` BIGINT(20) NOT NULL,
  `payment_id` BIGINT(20) NOT NULL,
  `provider_refund_ref` VARCHAR(150) NOT NULL,
  `refund_amount` DECIMAL(12,2) NOT NULL,
  `refund_status` VARCHAR(30) NOT NULL DEFAULT 'VERIFIED',
  `verification_source` VARCHAR(50) NOT NULL,
  `refunded_at` DATETIME(6) NOT NULL,
  `created_at` DATETIME(6) NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_refund_attempt_ref` (`payment_attempt_id`, `provider_refund_ref`),
  KEY `idx_refund_master` (`master_transaction_id`),
  KEY `idx_refund_payment` (`payment_id`),
  CONSTRAINT `fk_refund_master` FOREIGN KEY (`master_transaction_id`) REFERENCES `master_transactions` (`id`),
  CONSTRAINT `fk_refund_attempt` FOREIGN KEY (`payment_attempt_id`) REFERENCES `payment_attempts` (`id`),
  CONSTRAINT `fk_refund_payment` FOREIGN KEY (`payment_id`) REFERENCES `payments` (`id`),
  CONSTRAINT `chk_refund_amount` CHECK (`refund_amount` > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_uca1400_ai_ci;

-- 4. Create legacy_reconciliation_audit (immutable admin ownership reconciliation trail)
CREATE TABLE IF NOT EXISTS `legacy_reconciliation_audit` (
  `id` BIGINT(20) NOT NULL AUTO_INCREMENT,
  `master_transaction_id` BIGINT(20) NOT NULL,
  `previous_ownership_status` VARCHAR(30) NOT NULL,
  `new_ownership_status` VARCHAR(30) NOT NULL,
  `assigned_user_id` BIGINT(20) NOT NULL,
  `assigned_organization_id` VARCHAR(64) DEFAULT NULL,
  `reconciled_by_user_id` BIGINT(20) NOT NULL,
  `reconciliation_note` VARCHAR(500) NOT NULL,
  `reconciled_at` DATETIME(6) NOT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_legacy_audit_master` (`master_transaction_id`, `reconciled_at`),
  CONSTRAINT `fk_legacy_audit_master` FOREIGN KEY (`master_transaction_id`) REFERENCES `master_transactions` (`id`),
  CONSTRAINT `fk_legacy_audit_assigned_user` FOREIGN KEY (`assigned_user_id`) REFERENCES `users` (`id`),
  CONSTRAINT `fk_legacy_audit_org` FOREIGN KEY (`assigned_organization_id`) REFERENCES `organizations` (`organization_id`),
  CONSTRAINT `fk_legacy_audit_admin` FOREIGN KEY (`reconciled_by_user_id`) REFERENCES `users` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_uca1400_ai_ci;

-- =====================================================================
-- BACKFILL SEQUENCE (Atomic Transaction Recommended)
-- =====================================================================
START TRANSACTION;

-- Step A: 1:1 MasterTransaction per payment_splits (No LEAST(); strict PAID check)
INSERT INTO `master_transactions` (
  `master_ref`, `owner_scope_key`, `original_order_ref`, `transaction_mode`, `split_id`,
  `created_by_user_id`, `organization_id`, `ownership_status`,
  `customer_name`, `bill_amount`, `currency_code`,
  `paid_amount`, `refunded_amount`, `net_paid_amount`, `remaining_amount`, `overpaid_amount`,
  `status`, `record_source`, `business_created_at`, `created_at`, `updated_at`, `completed_at`
)
SELECT
  CONCAT('MTX-SPL-', ps.id),
  CASE
    WHEN ps.organization_id IS NOT NULL THEN CONCAT('ORG:', ps.organization_id)
    WHEN ps.created_by_user_id IS NOT NULL THEN CONCAT('USER:', ps.created_by_user_id)
    ELSE CONCAT('LEGACY:SPLIT:', ps.id)
  END,
  ps.split_reference,
  'SPLIT',
  ps.id,
  ps.created_by_user_id,
  ps.organization_id,
  CASE WHEN ps.created_by_user_id IS NOT NULL OR ps.organization_id IS NOT NULL
       THEN 'ASSIGNED' ELSE 'LEGACY_UNASSIGNED' END,
  LEFT((SELECT GROUP_CONCAT(DISTINCT a2.participant_name ORDER BY a2.id SEPARATOR ', ')
     FROM `payment_split_allocations` a2 WHERE a2.split_id = ps.id), 255),
  ps.total_amount,
  ps.currency_code,
  COALESCE(agg.paid_sum, 0.00),
  0.00,
  COALESCE(agg.paid_sum, 0.00),
  GREATEST(ps.total_amount - COALESCE(agg.paid_sum, 0.00), 0.00),
  GREATEST(COALESCE(agg.paid_sum, 0.00) - ps.total_amount, 0.00),
  CASE
    WHEN COALESCE(agg.paid_sum, 0.00) > ps.total_amount THEN 'OVERPAID'
    WHEN agg.total_cnt > 0
     AND agg.success_cnt = agg.total_cnt
     AND COALESCE(agg.alloc_sum, 0.00) = ps.total_amount
     AND COALESCE(agg.paid_sum, 0.00) = ps.total_amount THEN 'PAID'
    WHEN COALESCE(agg.paid_sum, 0.00) > 0 THEN 'PARTIALLY_PAID'
    ELSE 'CREATED'
  END,
  'BACKFILL_SPLIT',
  ps.created_at,
  ps.created_at,
  ps.updated_at,
  CASE
    WHEN agg.total_cnt > 0
     AND agg.success_cnt = agg.total_cnt
     AND COALESCE(agg.alloc_sum, 0.00) = ps.total_amount
     AND COALESCE(agg.paid_sum, 0.00) = ps.total_amount THEN ps.updated_at
    ELSE NULL
  END
FROM `payment_splits` ps
LEFT JOIN (
  SELECT
    `split_id`,
    COUNT(*) AS total_cnt,
    SUM(CASE WHEN UPPER(`status`) = 'SUCCESS' THEN 1 ELSE 0 END) AS success_cnt,
    SUM(`allocation_amount`) AS alloc_sum,
    SUM(CASE WHEN UPPER(`status`) = 'SUCCESS' THEN `paid_amount` ELSE 0.00 END) AS paid_sum
  FROM `payment_split_allocations`
  GROUP BY `split_id`
) agg ON agg.split_id = ps.id
WHERE ps.total_amount > 0
  AND NOT EXISTS (SELECT 1 FROM `master_transactions` m WHERE m.split_id = ps.id);

-- Step B: Direct allocation-linked payments (BACKFILL_ALLOC)
-- Preserves Payment 541 as FAILED and does not alter Allocation 271 (PENDING, paid_amount=0.00).
INSERT INTO `payment_attempts` (
  `master_transaction_id`, `allocation_id`, `payment_id`, `parent_attempt_id`, `attempt_number`,
  `gateway_provider`, `payment_method`, `attempt_amount`, `refunded_amount`, `status`,
  `merchant_order_ref`, `provider_transaction_ref`, `provider_master_ref`,
  `record_source`, `initiated_at`, `completed_at`, `created_at`, `updated_at`
)
SELECT
  m.id,
  a.id,
  p.id,
  NULL,
  ROW_NUMBER() OVER (PARTITION BY m.id ORDER BY p.id ASC)
    + COALESCE((SELECT MAX(pa2.attempt_number) FROM `payment_attempts` pa2 WHERE pa2.master_transaction_id = m.id), 0),
  COALESCE(p.gateway_provider, IF(p.merchant_order_ref LIKE 'SIM-ORD-%', 'QR_SIMULATOR', NULL)),
  COALESCE(p.payment_method, IF(p.merchant_order_ref LIKE 'SIM-ORD-%', 'QR_SIMULATOR', NULL)),
  CAST(p.amount AS DECIMAL(12,2)),
  0.00,
  UPPER(p.status),
  p.merchant_order_ref,
  COALESCE(p.transaction_id, p.pbl_order_ref),
  p.master_transaction_id,
  'BACKFILL_ALLOC',
  a.created_at,
  CASE WHEN UPPER(p.status) IN ('SUCCESS','FAILED','CANCELLED','TIMEOUT','EXPIRED','REFUNDED','INITIATION_FAILED')
       THEN a.updated_at ELSE NULL END,
  NOW(6),
  NOW(6)
FROM `payment_split_allocations` a
JOIN `payments` p ON p.id = a.payment_id
JOIN `master_transactions` m ON m.split_id = a.split_id
WHERE p.amount > 0
  AND UPPER(p.status) IN ('SUCCESS','PENDING','FAILED','CANCELLED','TIMEOUT','EXPIRED','INITIATION_FAILED','REFUNDED')
  AND NOT EXISTS (SELECT 1 FROM `payment_attempts` pa WHERE pa.payment_id = p.id);

-- Step C: Exact deterministic SIM-ORD-% simulator retries (BACKFILL_SIM)
-- Requires exact 1:1 session match + valid allocation belong-to-split + exact amount match.
INSERT INTO `payment_attempts` (
  `master_transaction_id`, `allocation_id`, `payment_id`, `parent_attempt_id`, `attempt_number`,
  `gateway_provider`, `payment_method`, `attempt_amount`, `refunded_amount`, `status`,
  `merchant_order_ref`, `provider_transaction_ref`, `provider_master_ref`,
  `record_source`, `initiated_at`, `completed_at`, `expires_at`, `created_at`, `updated_at`
)
SELECT
  m.id,
  exact.allocation_id,
  p.id,
  NULL,
  ROW_NUMBER() OVER (PARTITION BY m.id ORDER BY p.id ASC)
    + COALESCE((SELECT MAX(pa2.attempt_number) FROM `payment_attempts` pa2 WHERE pa2.master_transaction_id = m.id), 0),
  COALESCE(p.gateway_provider, 'QR_SIMULATOR'),
  COALESCE(p.payment_method, 'QR_SIMULATOR'),
  CAST(p.amount AS DECIMAL(12,2)),
  0.00,
  UPPER(p.status),
  p.merchant_order_ref,
  COALESCE(p.transaction_id, p.pbl_order_ref),
  p.master_transaction_id,
  'BACKFILL_SIM',
  exact.session_created_at,
  CASE WHEN UPPER(p.status) IN ('SUCCESS','FAILED','CANCELLED','TIMEOUT','EXPIRED','REFUNDED','INITIATION_FAILED')
       THEN exact.session_updated_at ELSE NULL END,
  exact.session_expires_at,
  NOW(6),
  NOW(6)
FROM (
  SELECT
    p.id AS payment_id,
    MIN(ss.split_id) AS split_id,
    MIN(a.id) AS allocation_id,
    MIN(ss.created_at) AS session_created_at,
    MIN(ss.updated_at) AS session_updated_at,
    MIN(ss.expires_at) AS session_expires_at
  FROM `payments` p
  JOIN `split_sessions` ss
    ON ss.join_policy = 'ALLOCATION_SIMULATOR'
   AND SUBSTRING(p.merchant_order_ref, 9) REGEXP '^[0-9A-Fa-f]{32}$'
   AND ss.session_code REGEXP CONCAT('^SIM-ALC-[0-9]+-', SUBSTRING(p.merchant_order_ref, 9), '$')
  JOIN `payment_split_allocations` a
    ON a.id = CAST(SUBSTRING_INDEX(SUBSTRING_INDEX(ss.session_code, '-', 3), '-', -1) AS UNSIGNED)
   AND a.split_id = ss.split_id
   AND CAST(p.amount AS DECIMAL(12,2)) = a.allocation_amount
  WHERE p.merchant_order_ref LIKE 'SIM-ORD-%'
    AND NOT EXISTS (SELECT 1 FROM `payment_attempts` pa WHERE pa.payment_id = p.id)
  GROUP BY p.id
  HAVING COUNT(DISTINCT ss.id) = 1 AND COUNT(DISTINCT a.id) = 1
) exact
JOIN `payments` p ON p.id = exact.payment_id
JOIN `master_transactions` m ON m.split_id = exact.split_id;

-- Step D: Approved historical Easebuzz split attempts (439, 483, 494) with strict deterministic validation
-- Links ONLY when allocation exists, belongs to referenced split, and payment amount == allocation_amount.
-- Does NOT modify allocation.payment_id, payment status, or invent timestamps/parent_attempt_id.
INSERT INTO `payment_attempts` (
  `master_transaction_id`, `allocation_id`, `payment_id`, `parent_attempt_id`, `attempt_number`,
  `gateway_provider`, `payment_method`, `attempt_amount`, `refunded_amount`, `status`,
  `merchant_order_ref`, `provider_transaction_ref`, `provider_master_ref`,
  `record_source`, `initiated_at`, `completed_at`, `created_at`, `updated_at`
)
SELECT
  m.id,
  a.id,
  p.id,
  NULL,
  ROW_NUMBER() OVER (PARTITION BY m.id ORDER BY p.id ASC)
    + COALESCE((SELECT MAX(pa2.attempt_number) FROM `payment_attempts` pa2 WHERE pa2.master_transaction_id = m.id), 0),
  p.gateway_provider,
  p.payment_method,
  CAST(p.amount AS DECIMAL(12,2)),
  0.00,
  UPPER(p.status),
  p.merchant_order_ref,
  COALESCE(p.transaction_id, p.pbl_order_ref),
  p.master_transaction_id,
  'BACKFILL_EASEBUZZ_SPLIT',
  NULL,
  NULL,
  NOW(6),
  NOW(6)
FROM (
  SELECT 439 AS payment_id, 92 AS expected_split_id, 189 AS expected_alloc_id
  UNION ALL SELECT 483, 109, 223
  UNION ALL SELECT 494, 113, 231
) approved
JOIN `payments` p ON p.id = approved.payment_id
JOIN `payment_split_allocations` a
  ON a.id = approved.expected_alloc_id
 AND a.split_id = approved.expected_split_id
 AND CAST(p.amount AS DECIMAL(12,2)) = a.allocation_amount
JOIN `master_transactions` m ON m.split_id = a.split_id
WHERE p.amount > 0
  AND NOT EXISTS (SELECT 1 FROM `payment_attempts` pa WHERE pa.payment_id = p.id);

-- Step E: Standalone legacy payments -> LEGACY_UNASSIGNED (NULL owner, NULL business timestamps)
INSERT INTO `master_transactions` (
  `master_ref`, `owner_scope_key`, `original_order_ref`, `transaction_mode`, `split_id`,
  `created_by_user_id`, `organization_id`, `ownership_status`,
  `customer_name`, `bill_amount`, `currency_code`,
  `paid_amount`, `refunded_amount`, `net_paid_amount`, `remaining_amount`, `overpaid_amount`,
  `status`, `payment_method_summary`, `record_source`,
  `business_created_at`, `created_at`, `updated_at`, `completed_at`
)
SELECT
  CONCAT('MTX-PAY-', p.id),
  CONCAT('LEGACY:PAY:', p.id),
  COALESCE(p.merchant_order_ref, p.transaction_id),
  'STANDALONE',
  NULL,
  NULL,
  NULL,
  'LEGACY_UNASSIGNED',
  p.customer_name,
  CAST(p.amount AS DECIMAL(12,2)),
  'INR',
  CASE WHEN UPPER(p.status) = 'SUCCESS' THEN CAST(p.amount AS DECIMAL(12,2)) ELSE 0.00 END,
  0.00,
  CASE WHEN UPPER(p.status) = 'SUCCESS' THEN CAST(p.amount AS DECIMAL(12,2)) ELSE 0.00 END,
  CASE WHEN UPPER(p.status) = 'SUCCESS' THEN 0.00 ELSE CAST(p.amount AS DECIMAL(12,2)) END,
  0.00,
  CASE UPPER(p.status)
    WHEN 'SUCCESS' THEN 'PAID'
    WHEN 'INITIATION_FAILED' THEN 'FAILED'
    WHEN 'TIMEOUT' THEN 'EXPIRED'
    WHEN 'PENDING' THEN 'PENDING'
    WHEN 'CANCELLED' THEN 'CANCELLED'
    WHEN 'EXPIRED' THEN 'EXPIRED'
    WHEN 'FAILED' THEN 'FAILED'
    ELSE 'FAILED'
  END,
  COALESCE(p.payment_method, p.gateway_provider),
  'BACKFILL_STANDALONE',
  NULL,
  NOW(6),
  NOW(6),
  NULL
FROM `payments` p
WHERE p.amount > 0
  AND UPPER(p.status) IN ('SUCCESS','PENDING','FAILED','CANCELLED','TIMEOUT','EXPIRED','INITIATION_FAILED')
  AND NOT EXISTS (SELECT 1 FROM `payment_attempts` pa WHERE pa.payment_id = p.id)
  AND NOT EXISTS (SELECT 1 FROM `master_transactions` m WHERE m.master_ref = CONCAT('MTX-PAY-', p.id));

INSERT INTO `payment_attempts` (
  `master_transaction_id`, `allocation_id`, `payment_id`, `parent_attempt_id`, `attempt_number`,
  `gateway_provider`, `payment_method`, `attempt_amount`, `refunded_amount`, `status`,
  `merchant_order_ref`, `provider_transaction_ref`, `provider_master_ref`,
  `record_source`, `initiated_at`, `completed_at`, `created_at`, `updated_at`
)
SELECT
  m.id,
  NULL,
  p.id,
  NULL,
  1,
  p.gateway_provider,
  p.payment_method,
  CAST(p.amount AS DECIMAL(12,2)),
  0.00,
  UPPER(p.status),
  p.merchant_order_ref,
  COALESCE(p.transaction_id, p.pbl_order_ref),
  p.master_transaction_id,
  'BACKFILL_STANDALONE',
  NULL,
  NULL,
  NOW(6),
  NOW(6)
FROM `payments` p
JOIN `master_transactions` m ON m.master_ref = CONCAT('MTX-PAY-', p.id)
WHERE NOT EXISTS (SELECT 1 FROM `payment_attempts` pa WHERE pa.payment_id = p.id);

COMMIT;
