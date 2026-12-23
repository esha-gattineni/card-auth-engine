-- V12__clearing_reconciliation.sql
-- Compares the card network's clearing files with our own books.
--
-- Clearing is the network telling us the final amount of each payment. Each record in the file
-- is called a presentment. Settlement, when banks actually pay each other, comes later and is
-- a different thing: nothing here says money has reached a bank.

ALTER TABLE ledger_transactions DROP CONSTRAINT ledger_transactions_kind_check;
ALTER TABLE ledger_transactions ADD CONSTRAINT ledger_transactions_kind_check CHECK (kind IN (
  'funding', 'auth_hold', 'hold_release', 'capture', 'refund', 'clearing_correction'));

CREATE INDEX ledger_transactions_reference_idx ON ledger_transactions (reference_id);
CREATE INDEX captures_time_idx ON captures (created_at);
CREATE INDEX authorizations_uncleared_idx ON authorizations (created_at) WHERE status = 'approved';

-- One row per file compared
CREATE TABLE reconciliation_runs (
  id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  business_date    date NOT NULL,
  cutoff           timestamptz NOT NULL,
  -- The same file uploaded twice is recognised and not processed again
  file_sha256      char(64) NOT NULL UNIQUE,
  presentments     int NOT NULL,
  presented_minor  bigint NOT NULL,
  matched          int NOT NULL DEFAULT 0,
  created_at       timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX reconciliation_runs_time_idx ON reconciliation_runs (created_at DESC);

-- Every record the network ever sent, exactly as sent. clearing_id is deliberately not unique:
-- the network sending one twice, even days apart, is something we need to see.
CREATE TABLE presentments (
  id               bigserial PRIMARY KEY,
  run_id           uuid NOT NULL REFERENCES reconciliation_runs(id),
  clearing_id      text NOT NULL,
  network_auth_id  text NOT NULL,
  amount_minor     bigint NOT NULL CHECK (amount_minor > 0)
);

CREATE INDEX presentments_run_idx ON presentments (run_id, id);
CREATE INDEX presentments_clearing_idx ON presentments (clearing_id, id);
CREATE INDEX presentments_auth_idx ON presentments (network_auth_id, id);

CREATE TRIGGER presentments_append_only
  BEFORE UPDATE OR DELETE ON presentments
  FOR EACH ROW EXECUTE FUNCTION reject_ledger_change();

-- What didn't match, and what a person decided about it
CREATE TABLE discrepancies (
  id                uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  run_id            uuid NOT NULL REFERENCES reconciliation_runs(id),
  kind              text NOT NULL CHECK (kind IN (
                      'missing_clearing', 'unmatched_presentment', 'duplicate_presentment',
                      'amount_mismatch', 'reversal_clearing_conflict')),
  clearing_id       text,          -- NULL: an approval the network never sent anything for
  network_auth_id   text NOT NULL,
  authorization_id  uuid REFERENCES authorizations(id),
  approved_minor    bigint,        -- what we approved
  presented_minor   bigint,        -- what the network's file says
  booked_minor      bigint NOT NULL, -- what our books had charged for it when the file was compared
  explanation       text NOT NULL,
  created_at        timestamptz NOT NULL DEFAULT now(),

  resolved_by       text CHECK (length(btrim(resolved_by)) BETWEEN 1 AND 100),
  resolution_note   text CHECK (length(btrim(resolution_note)) BETWEEN 1 AND 500),
  resolved_at       timestamptz,
  books_action      text CHECK (books_action IN ('none', 'hold_released', 'charge_recorded', 'charge_corrected')),
  correction_minor  bigint,        -- only for charge_corrected: + charged more, - charged less
  -- The new ledger transactions this decision added, if any
  ledger_transaction_ids  uuid[] NOT NULL DEFAULT '{}',

  CONSTRAINT resolved_is_complete CHECK (
    num_nonnulls(resolved_by, resolution_note, resolved_at, books_action) IN (0, 4)),
  CONSTRAINT correction_has_amount CHECK (
    (books_action IS NOT DISTINCT FROM 'charge_corrected') = (correction_minor IS NOT NULL)),
  CONSTRAINT books_change_has_ledger_entry CHECK (
    (COALESCE(books_action, 'none') = 'none') = (cardinality(ledger_transaction_ids) = 0))
);

CREATE INDEX discrepancies_run_idx ON discrepancies (run_id);
CREATE INDEX discrepancies_auth_idx ON discrepancies (network_auth_id);
CREATE INDEX discrepancies_correction_idx ON discrepancies (clearing_id) WHERE correction_minor IS NOT NULL;

-- The audit trail: a discrepancy can be resolved once, and nothing else about it ever changes.
CREATE FUNCTION protect_discrepancy() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'UPDATE' AND OLD.resolved_at IS NULL
     AND (OLD.id, OLD.run_id, OLD.kind, OLD.clearing_id, OLD.network_auth_id, OLD.authorization_id,
          OLD.approved_minor, OLD.presented_minor, OLD.booked_minor, OLD.explanation, OLD.created_at)
         IS NOT DISTINCT FROM
         (NEW.id, NEW.run_id, NEW.kind, NEW.clearing_id, NEW.network_auth_id, NEW.authorization_id,
          NEW.approved_minor, NEW.presented_minor, NEW.booked_minor, NEW.explanation, NEW.created_at) THEN
    RETURN NEW;
  END IF;
  RAISE EXCEPTION 'discrepancies are an audit trail: they can be resolved once, never changed or deleted'
    USING ERRCODE = 'insufficient_privilege';
END $$;

CREATE TRIGGER discrepancies_protected
  BEFORE UPDATE OR DELETE ON discrepancies
  FOR EACH ROW EXECUTE FUNCTION protect_discrepancy();
