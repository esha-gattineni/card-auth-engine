-- V11__stand_in_advices.sql
-- Decisions the card network made while our engine was down. They used to wait in memory, so a
-- restart lost them: the merchant had been told yes and our books never heard about it.
-- In real life this table would live on the network's side.
CREATE TABLE stand_in_advices (
  -- One decision per payment id, however many times the swipe is sent
  network_auth_id   text PRIMARY KEY,
  card_id           uuid NOT NULL REFERENCES cards(id),
  amount_minor      bigint NOT NULL CHECK (amount_minor > 0),
  currency          char(3) NOT NULL,
  merchant_name     text NOT NULL,
  mcc               char(4) NOT NULL,
  merchant_country  char(2),
  approved          boolean NOT NULL,
  reason            text,
  -- pending = our engine hasn't recorded it yet; failed = it can't, a person must look
  status            text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'recorded', 'failed')),
  attempts          integer NOT NULL DEFAULT 0,
  last_error        text,
  decided_at        timestamptz NOT NULL DEFAULT now(),
  settled_at        timestamptz,
  CONSTRAINT settled_when_done CHECK ((status = 'pending') = (settled_at IS NULL))
);

CREATE INDEX stand_in_advices_pending_idx ON stand_in_advices (decided_at) WHERE status = 'pending';
