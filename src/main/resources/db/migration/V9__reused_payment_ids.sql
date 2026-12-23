-- V9__reused_payment_ids.sql
-- A payment id that comes back with a different payment is refused, and an operator is told.
-- The original payment's details are already on the authorizations row, so nothing is needed
-- there and existing rows are protected too. Only the alert is new.

ALTER TABLE risk_alerts ADD COLUMN network_auth_id text;

ALTER TABLE risk_alerts DROP CONSTRAINT risk_alerts_kind_check;
ALTER TABLE risk_alerts ADD CONSTRAINT risk_alerts_kind_check
  CHECK (kind IN ('card_testing_card', 'card_testing_merchant', 'payment_id_reused'));

ALTER TABLE risk_alerts DROP CONSTRAINT risk_alerts_action_check;
ALTER TABLE risk_alerts ADD CONSTRAINT risk_alerts_action_check
  CHECK (action IN ('card_frozen', 'merchant_blocked', 'payment_refused', 'advice_not_recorded'));

ALTER TABLE risk_alerts ADD CONSTRAINT reused_id_is_named
  CHECK (kind <> 'payment_id_reused' OR network_auth_id IS NOT NULL);

-- A client stuck retrying the same bad request raises one alert, not thousands
CREATE UNIQUE INDEX risk_alerts_reused_id_once_idx ON risk_alerts (network_auth_id, action, md5(detail))
  WHERE kind = 'payment_id_reused';
