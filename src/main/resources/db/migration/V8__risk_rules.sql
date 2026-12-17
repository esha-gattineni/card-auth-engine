-- V8__risk_rules.sql
-- Three additions that risk teams ask for:
--   1. Velocity limits: at most N approved swipes, or $X, in a rolling window.
--   2. Card-testing detection: bursts of tiny swipes are declined, the card is frozen,
--      and an alert is raised.
--   3. Safe rule changes: every change to a card's rules is a numbered version, a draft can
--      run in shadow on live traffic (recording what it would have said, deciding nothing),
--      and every authorization is stamped with the rules version that decided it.

-- 1. Velocity limits live with the card's other rules, as a small JSON list:
--    [{"window_minutes": 60, "max_count": 5, "max_amount_minor": 50000}]
ALTER TABLE card_controls
  ADD COLUMN velocity jsonb,
  -- 3. Rule versions and the shadow draft
  ADD COLUMN version integer NOT NULL DEFAULT 1 CHECK (version >= 1),
  ADD COLUMN shadow_controls jsonb,
  ADD COLUMN shadow_version integer,
  ADD COLUMN shadow_started_at timestamptz,
  ADD CONSTRAINT shadow_is_complete CHECK (
    (shadow_controls IS NULL AND shadow_version IS NULL AND shadow_started_at IS NULL) OR
    (shadow_controls IS NOT NULL AND shadow_version IS NOT NULL AND shadow_started_at IS NOT NULL));

-- Every version of every card's rules, live or shadow. Append-only, like the ledger.
CREATE TABLE card_control_versions (
  card_id     uuid NOT NULL REFERENCES cards(id),
  version     integer NOT NULL CHECK (version >= 1),
  kind        text NOT NULL CHECK (kind IN ('live', 'shadow')),
  controls    jsonb NOT NULL,
  note        text,
  created_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (card_id, version)
);

CREATE TRIGGER card_control_versions_append_only
  BEFORE UPDATE OR DELETE ON card_control_versions
  FOR EACH ROW EXECUTE FUNCTION reject_ledger_change();

-- Version 1 for every card that already exists
INSERT INTO card_control_versions (card_id, version, kind, controls, note)
SELECT card_id, 1, 'live',
       jsonb_strip_nulls(jsonb_build_object(
         'per_txn_limit_minor', per_txn_limit_minor,
         'monthly_limit_minor', monthly_limit_minor,
         'allowed_mccs', allowed_mccs,
         'blocked_mccs', blocked_mccs)),
       'Rules before versioning'
  FROM card_controls;

ALTER TABLE authorizations
  -- Which version of the card's rules made this decision
  ADD COLUMN controls_version integer,
  -- What the shadow draft would have said, when one was running
  ADD COLUMN shadow_version integer,
  ADD COLUMN shadow_approved boolean,
  ADD COLUMN shadow_decline_reason text,
  ADD CONSTRAINT shadow_has_verdict CHECK (
    (shadow_version IS NULL AND shadow_approved IS NULL AND shadow_decline_reason IS NULL) OR
    (shadow_version IS NOT NULL AND shadow_approved IS NOT NULL
      AND (shadow_approved = (shadow_decline_reason IS NULL))));

CREATE INDEX authorizations_shadow_idx ON authorizations (card_id, shadow_version)
  WHERE shadow_version IS NOT NULL;

-- 2. Card testing: looked up by merchant, over the last few minutes, for small amounts only
CREATE INDEX authorizations_small_by_merchant_idx ON authorizations (merchant_name, created_at DESC)
  WHERE amount_minor <= 500;

CREATE TABLE risk_alerts (
  id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  kind           text NOT NULL CHECK (kind IN ('card_testing_card', 'card_testing_merchant')),
  card_id        uuid REFERENCES cards(id),
  company_id     uuid REFERENCES companies(id),
  merchant_name  text,
  detail         text NOT NULL,
  -- what the engine did about it
  action         text NOT NULL CHECK (action IN ('card_frozen', 'merchant_blocked')),
  created_at     timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX risk_alerts_time_idx ON risk_alerts (created_at DESC);
CREATE INDEX risk_alerts_merchant_idx ON risk_alerts (merchant_name, created_at DESC);

-- New decline reasons
ALTER TABLE authorizations DROP CONSTRAINT authorizations_decline_reason_check;
ALTER TABLE authorizations ADD CONSTRAINT authorizations_decline_reason_check CHECK (decline_reason IN (
  'card_frozen',
  'card_closed',
  'currency_not_supported',
  'merchant_category_blocked',
  'over_transaction_limit',
  'over_monthly_limit',
  'velocity_limit',
  'suspected_card_testing',
  'insufficient_funds',
  'stand_in_declined',
  'outside_agent_mandate'));

ALTER TABLE authorizations DROP CONSTRAINT authorizations_engine_decline_reason_check;
ALTER TABLE authorizations ADD CONSTRAINT authorizations_engine_decline_reason_check CHECK (engine_decline_reason IN (
  'card_frozen', 'card_closed', 'currency_not_supported', 'merchant_category_blocked',
  'over_transaction_limit', 'over_monthly_limit', 'velocity_limit', 'suspected_card_testing',
  'insufficient_funds', 'outside_agent_mandate'));

ALTER TABLE authorizations ADD CONSTRAINT authorizations_shadow_decline_reason_check CHECK (shadow_decline_reason IN (
  'card_frozen', 'card_closed', 'currency_not_supported', 'merchant_category_blocked',
  'over_transaction_limit', 'over_monthly_limit', 'velocity_limit', 'suspected_card_testing',
  'insufficient_funds', 'outside_agent_mandate'));

-- Agent cards: a person must approve purchases above a threshold
ALTER TABLE agent_mandates
  ADD COLUMN approval_above_minor bigint CHECK (approval_above_minor > 0),
  ADD COLUMN max_purchases_per_hour integer CHECK (max_purchases_per_hour > 0);

CREATE TABLE agent_approvals (
  id               uuid PRIMARY KEY,
  card_id          uuid NOT NULL REFERENCES cards(id),
  intent_id        uuid NOT NULL UNIQUE REFERENCES agent_intents(id),
  status           text NOT NULL DEFAULT 'pending'
                     CHECK (status IN ('pending', 'approving', 'approved', 'declined', 'expired')),
  merchant_country char(2),
  decided_by       text,
  decided_at       timestamptz,
  authorization_id uuid UNIQUE REFERENCES authorizations(id),
  expires_at       timestamptz NOT NULL,
  created_at       timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX agent_approvals_pending_idx ON agent_approvals (card_id, created_at DESC) WHERE status = 'pending';
