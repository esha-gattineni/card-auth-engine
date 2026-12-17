-- V7__agent_cards.sql
-- Agent cards: virtual cards issued to an AI agent under a mandate a human wrote.
-- The card's normal controls hold the per-purchase limit and merchant categories;
-- the mandate adds a total budget, allowed merchants, expiry, single use, and
-- whether every purchase needs a "consistent" verdict from the AI copilot.

CREATE TABLE agent_mandates (
  card_id               uuid PRIMARY KEY REFERENCES cards(id),
  agent_name            text NOT NULL CHECK (length(agent_name) BETWEEN 1 AND 100),
  purpose               text NOT NULL CHECK (length(purpose) BETWEEN 3 AND 1000),
  budget_minor          bigint CHECK (budget_minor > 0),
  allowed_merchants     text[],
  expires_at            timestamptz,
  single_use            boolean NOT NULL DEFAULT false,
  require_intent_check  boolean NOT NULL DEFAULT true,
  -- SHA-256 of the mandate as issued. Stored on every authorization it governed,
  -- so anyone can later prove which instructions a purchase was checked against.
  mandate_hash          char(64) NOT NULL,
  created_at            timestamptz NOT NULL DEFAULT now()
);

-- Every purchase an agent asked to make, with the copilot's verdict.
-- Kept even when the swipe is declined: this is the audit trail of what the agent tried.
CREATE TABLE agent_intents (
  id                uuid PRIMARY KEY,
  card_id           uuid NOT NULL REFERENCES cards(id),
  mandate_hash      char(64) NOT NULL,
  merchant_name     text NOT NULL,
  mcc               char(4) NOT NULL,
  amount_minor      bigint NOT NULL CHECK (amount_minor > 0),
  description       text NOT NULL,
  verdict           text NOT NULL CHECK (verdict IN (
                      'consistent', 'inconsistent', 'unclear', 'unavailable', 'not_required')),
  reason            text,
  model_used        text,
  authorization_id  uuid UNIQUE REFERENCES authorizations(id),
  created_at        timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX agent_intents_card_time_idx ON agent_intents (card_id, created_at DESC);

ALTER TABLE authorizations ADD COLUMN mandate_hash char(64);

ALTER TABLE authorizations DROP CONSTRAINT authorizations_decline_reason_check;
ALTER TABLE authorizations ADD CONSTRAINT authorizations_decline_reason_check CHECK (decline_reason IN (
  'card_frozen',
  'card_closed',
  'currency_not_supported',
  'merchant_category_blocked',
  'over_transaction_limit',
  'over_monthly_limit',
  'insufficient_funds',
  'stand_in_declined',
  'outside_agent_mandate'));

ALTER TABLE authorizations DROP CONSTRAINT authorizations_engine_decline_reason_check;
ALTER TABLE authorizations ADD CONSTRAINT authorizations_engine_decline_reason_check CHECK (engine_decline_reason IN (
  'card_frozen', 'card_closed', 'currency_not_supported', 'merchant_category_blocked',
  'over_transaction_limit', 'over_monthly_limit', 'insufficient_funds', 'outside_agent_mandate'));
