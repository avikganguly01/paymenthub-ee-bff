-- PHEE-530: amounts kept their cents nowhere. Transfer and transaction-request amounts and fees were
-- decimal(38,0), so MySQL rounded 10.50 to 11; batch amounts were bigint. Four decimal places cover every
-- ISO 4217 currency and the Mojaloop amount format. Existing whole amounts are unchanged.
ALTER TABLE transfers
    ALTER COLUMN AMOUNT TYPE DECIMAL(19,4),
    ALTER COLUMN PAYEE_FEE TYPE DECIMAL(19,4),
    ALTER COLUMN PAYER_FEE TYPE DECIMAL(19,4);

ALTER TABLE transaction_requests
    ALTER COLUMN AMOUNT TYPE DECIMAL(19,4),
    ALTER COLUMN PAYEE_FEE TYPE DECIMAL(19,4),
    ALTER COLUMN PAYER_FEE TYPE DECIMAL(19,4);

ALTER TABLE batches
    ALTER COLUMN TOTAL_AMOUNT TYPE DECIMAL(19,4),
    ALTER COLUMN ONGOING_AMOUNT TYPE DECIMAL(19,4),
    ALTER COLUMN FAILED_AMOUNT TYPE DECIMAL(19,4),
    ALTER COLUMN COMPLETED_AMOUNT TYPE DECIMAL(19,4),
    ALTER COLUMN APPROVED_AMOUNT TYPE DECIMAL(19,4),
    ALTER COLUMN APPROVED_AMOUNT SET DEFAULT 0;

-- PHEE-529: a batch holds one currency (bulk-processor rejects a file that mixes them), and its
-- sub-batches carry the same one. The importer sets it when it creates the row.
ALTER TABLE batches
    ADD COLUMN CURRENCY varchar(3) DEFAULT NULL;

-- Existing batches: the currency of their transfers, where those agree. A sub-batch's transfers are filed under
-- its SUB_BATCH_ID, a parent's (rejected payees, closed loop) under its BATCH_ID. transfers.CURRENCY is unvalidated
-- varchar(255): only three-letter values are taken, trimmed and upper-cased, so a longer one can't fail this
-- migration under strict mode (MySQL DDL isn't transactional; a failed V48 would block every later migration).
UPDATE batches b
   SET CURRENCY = t.CURRENCY
  FROM (SELECT COALESCE(SUB_BATCH_ID, BATCH_ID) AS ID, MIN(UPPER(TRIM(CURRENCY))) AS CURRENCY
          FROM transfers
         WHERE BATCH_ID IS NOT NULL AND CHAR_LENGTH(TRIM(CURRENCY)) = 3
         GROUP BY COALESCE(SUB_BATCH_ID, BATCH_ID)
        HAVING COUNT(DISTINCT UPPER(TRIM(CURRENCY))) = 1) t
 WHERE t.ID = COALESCE(b.SUB_BATCH_ID, b.BATCH_ID);

-- A parent whose own row found no transfers takes its sub-batches' currency, where they agree.
UPDATE batches p
   SET CURRENCY = s.CURRENCY
  FROM (SELECT BATCH_ID, MIN(CURRENCY) AS CURRENCY
          FROM batches
         WHERE SUB_BATCH_ID IS NOT NULL AND CURRENCY IS NOT NULL
         GROUP BY BATCH_ID
        HAVING COUNT(DISTINCT CURRENCY) = 1) s
 WHERE s.BATCH_ID = p.BATCH_ID
   AND p.SUB_BATCH_ID IS NULL AND p.CURRENCY IS NULL;

-- A sub-batch with no transfers of its own takes its parent's (a sub-batch has its parent's currency).
UPDATE batches s
   SET CURRENCY = p.CURRENCY
  FROM batches p
 WHERE p.BATCH_ID = s.BATCH_ID AND p.SUB_BATCH_ID IS NULL
   AND s.SUB_BATCH_ID IS NOT NULL AND s.CURRENCY IS NULL AND p.CURRENCY IS NOT NULL;
