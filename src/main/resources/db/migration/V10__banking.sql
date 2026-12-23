-- V10__banking.sql
-- The rest of a company's money, around the cards:
--   1. Bank payments: pay a supplier by bank transfer, with a second person's approval for big ones.
--   2. Disputes: a cardholder contests a charge and gets a temporary credit until it's decided.
--   3. Settlement: compare the card network's daily file with our own books, line by line.
-- Statements need no tables: they are read straight from the ledger.

INSERT INTO accounts (id, company_id, kind, allow_negative) VALUES
  -- Bank payments sent but not confirmed by the bank yet. Can never go below zero.
  ('a0000000-0000-0000-0000-000000000004', NULL, 'payments_in_transit', false),
  -- The outside world: suppliers' banks
  ('a0000000-0000-0000-0000-000000000005', NULL, 'external_bank',       false),
  -- Temporary credits the bank is fronting. Negative by design: its balance is how much is out.
  ('a0000000-0000-0000-0000-000000000006', NULL, 'dispute_credits',     true);

ALTER TABLE ledger_transactions DROP CONSTRAINT ledger_transactions_kind_check;
ALTER TABLE ledger_transactions ADD CONSTRAINT ledger_transactions_kind_check CHECK (kind IN (
  'funding', 'auth_hold', 'hold_release', 'capture', 'refund',
  'payment', 'payment_settled', 'payment_returned',
  'dispute_credit', 'dispute_won', 'dispute_lost'));

-- ---------------------------------------------------------------------------
-- 1. Bank payments
-- ---------------------------------------------------------------------------

CREATE TABLE payees (
  id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  company_id      uuid NOT NULL REFERENCES companies(id),
  name            text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
  routing_number  char(9) NOT NULL CHECK (routing_number ~ '^[0-9]{9}$'),
  -- Like cards: only the last 4 digits are ever stored
  account_last4   char(4) NOT NULL CHECK (account_last4 ~ '^[0-9]{4}$'),
  created_at      timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX payees_company_idx ON payees (company_id);

CREATE TABLE bank_payments (
  id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  company_id      uuid NOT NULL REFERENCES companies(id),
  payee_id        uuid NOT NULL REFERENCES payees(id),
  amount_minor    bigint NOT NULL CHECK (amount_minor > 0),
  memo            text CHECK (length(memo) <= 140),
  status          text NOT NULL CHECK (status IN (
                    'pending_approval',  -- waiting for a second person; no money has moved
                    'processing',        -- sent to the bank; the money has left the balance
                    'settled',           -- the supplier's bank has it
                    'rejected',          -- the second person said no
                    'returned')),        -- the supplier's bank sent it back
  needs_approval  boolean NOT NULL,
  created_by      text NOT NULL CHECK (length(created_by) BETWEEN 1 AND 100),
  decided_by      text CHECK (length(decided_by) BETWEEN 1 AND 100),
  decided_at      timestamptz,
  settle_after    timestamptz,
  settled_at      timestamptz,
  return_code     text,
  returned_at     timestamptz,
  created_at      timestamptz NOT NULL DEFAULT now(),
  -- The four-eyes rule, enforced here so no bug in the app can skip it:
  -- money that needs approval can't move until someone other than its creator approved it.
  CONSTRAINT approved_by_someone_else CHECK (
    NOT needs_approval
    OR status IN ('pending_approval', 'rejected')
    OR (decided_by IS NOT NULL AND lower(btrim(decided_by)) <> lower(btrim(created_by)))),
  CONSTRAINT returned_has_code CHECK ((status = 'returned') = (return_code IS NOT NULL))
);

CREATE INDEX bank_payments_company_idx ON bank_payments (company_id, created_at DESC);
CREATE INDEX bank_payments_payee_idx ON bank_payments (payee_id, created_at DESC);
CREATE INDEX bank_payments_due_idx ON bank_payments (settle_after) WHERE status = 'processing';

-- ---------------------------------------------------------------------------
-- 2. Disputes (chargebacks)
-- ---------------------------------------------------------------------------

CREATE TABLE disputes (
  id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  authorization_id   uuid NOT NULL REFERENCES authorizations(id),
  company_id         uuid NOT NULL REFERENCES companies(id),
  amount_minor       bigint NOT NULL CHECK (amount_minor > 0),
  reason             text NOT NULL CHECK (reason IN (
                       'fraud', 'duplicate', 'not_received', 'not_as_described', 'wrong_amount')),
  note               text CHECK (length(note) <= 1000),
  status             text NOT NULL DEFAULT 'waiting_for_merchant' CHECK (status IN (
                       'waiting_for_merchant', 'under_review', 'won', 'lost')),
  merchant_evidence  text CHECK (length(merchant_evidence) <= 2000),
  respond_by         timestamptz NOT NULL,
  resolution         text,
  -- If the company already spent the temporary credit, what the bank couldn't take back
  unrecovered_minor  bigint NOT NULL DEFAULT 0,
  resolved_at        timestamptz,
  created_at         timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT resolved_when_decided CHECK ((status IN ('won', 'lost')) = (resolved_at IS NOT NULL)),
  CONSTRAINT unrecovered_only_when_lost CHECK (
    unrecovered_minor >= 0 AND unrecovered_minor <= amount_minor AND (status = 'lost' OR unrecovered_minor = 0))
);

CREATE INDEX disputes_company_idx ON disputes (company_id, created_at DESC);
CREATE INDEX disputes_authorization_idx ON disputes (authorization_id);
CREATE INDEX disputes_deadline_idx ON disputes (respond_by) WHERE status = 'waiting_for_merchant';
CREATE INDEX disputes_won_time_idx ON disputes (resolved_at) WHERE status = 'won';

-- ---------------------------------------------------------------------------
-- 3. Settlement
-- ---------------------------------------------------------------------------

CREATE TABLE settlement_runs (
  id                uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  business_date     date NOT NULL,
  cutoff            timestamptz NOT NULL,
  -- The same file uploaded twice is recognised and not processed again
  file_sha256       char(64) NOT NULL UNIQUE,
  file_lines        int NOT NULL,
  file_total_minor  bigint NOT NULL,
  our_lines         int NOT NULL,
  our_total_minor   bigint NOT NULL,
  matched           int NOT NULL,
  created_at        timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX settlement_runs_time_idx ON settlement_runs (created_at DESC);

CREATE TABLE settlement_breaks (
  id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  run_id       uuid NOT NULL REFERENCES settlement_runs(id),
  kind         text NOT NULL CHECK (kind IN (
                 'missing_from_file', 'missing_from_ledger', 'amount_mismatch', 'duplicate_in_file')),
  line_type    text NOT NULL CHECK (line_type IN ('charge', 'refund', 'chargeback')),
  network_id   text NOT NULL,
  file_minor   bigint,
  our_minor    bigint,
  resolved_by  text,
  resolution   text,
  resolved_at  timestamptz,
  CONSTRAINT resolved_is_complete CHECK (
    (resolved_at IS NULL AND resolved_by IS NULL AND resolution IS NULL)
    OR (resolved_at IS NOT NULL AND resolved_by IS NOT NULL AND resolution IS NOT NULL))
);

CREATE INDEX settlement_breaks_run_idx ON settlement_breaks (run_id);

-- Settlement and statements read by time
CREATE INDEX captures_time_idx ON captures (created_at);
CREATE INDEX refunds_time_idx ON refunds (created_at);
