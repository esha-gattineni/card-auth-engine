-- seed.sql
-- Demo data with fixed IDs, so the simulator and load test can use them.
-- The app loads this automatically on startup when there are no companies yet
-- (app.demo.seed-on-startup). You can also run it by hand: make db-seed.

BEGIN;

-- System accounts a0...01 (funding source) and a0...02 (network settlement)
-- are created by migration V2, so they exist in every environment.

-- Companies
INSERT INTO companies (id, name) VALUES
  ('c0000000-0000-0000-0000-000000000001', 'Acme Robotics'),
  ('c0000000-0000-0000-0000-000000000002', 'Tiny Coffee Co');

-- Each company gets an "available" and a "held" account.
INSERT INTO accounts (id, company_id, kind) VALUES
  ('a0000000-0000-0000-0000-000000000011', 'c0000000-0000-0000-0000-000000000001', 'company_available'),
  ('a0000000-0000-0000-0000-000000000012', 'c0000000-0000-0000-0000-000000000001', 'company_held'),
  ('a0000000-0000-0000-0000-000000000021', 'c0000000-0000-0000-0000-000000000002', 'company_available'),
  ('a0000000-0000-0000-0000-000000000022', 'c0000000-0000-0000-0000-000000000002', 'company_held');

-- Fund them through the ledger (never by editing balance_minor directly).
-- Acme: $10,000.00   Tiny Coffee: $40.00 (good for "insufficient funds" demos)
INSERT INTO ledger_transactions (id, kind, reference_id, description) VALUES
  ('f0000000-0000-0000-0000-000000000001', 'funding', 'c0000000-0000-0000-0000-000000000001', 'Initial top-up'),
  ('f0000000-0000-0000-0000-000000000002', 'funding', 'c0000000-0000-0000-0000-000000000002', 'Initial top-up');

INSERT INTO ledger_entries (transaction_id, account_id, amount_minor, currency) VALUES
  ('f0000000-0000-0000-0000-000000000001', 'a0000000-0000-0000-0000-000000000001', -1000000, 'USD'),
  ('f0000000-0000-0000-0000-000000000001', 'a0000000-0000-0000-0000-000000000011',  1000000, 'USD'),
  ('f0000000-0000-0000-0000-000000000002', 'a0000000-0000-0000-0000-000000000001',    -4000, 'USD'),
  ('f0000000-0000-0000-0000-000000000002', 'a0000000-0000-0000-0000-000000000021',     4000, 'USD');

-- Cards
INSERT INTO cards (id, company_id, cardholder_name, last4, status) VALUES
  ('d0000000-0000-0000-0000-000000000001', 'c0000000-0000-0000-0000-000000000001', 'Maya Chen (Engineering)', '4242', 'active'),
  ('d0000000-0000-0000-0000-000000000002', 'c0000000-0000-0000-0000-000000000001', 'Leo Park (Sales)',        '1881', 'active'),
  ('d0000000-0000-0000-0000-000000000003', 'c0000000-0000-0000-0000-000000000001', 'Old Contractor Card',     '0007', 'frozen'),
  ('d0000000-0000-0000-0000-000000000004', 'c0000000-0000-0000-0000-000000000002', 'Sam Rivera (Owner)',      '5150', 'active');

-- Spending rules
-- Common merchant category codes (MCC):
--   5734 software stores   5817 digital goods/SaaS   4511 airlines
--   7011 hotels            5812 restaurants          5813 bars
--   5411 grocery           7995 gambling             4121 taxis/rideshare
INSERT INTO card_controls (card_id, per_txn_limit_minor, monthly_limit_minor, allowed_mccs, blocked_mccs, velocity) VALUES
  -- Maya: software only, $200 per purchase, $500 a month
  ('d0000000-0000-0000-0000-000000000001', 20000, 50000, ARRAY['5734','5817'], NULL, NULL),
  -- Leo: travel and meals, $2,000 a month, no bars or gambling, at most $1,000 in any 24 hours
  ('d0000000-0000-0000-0000-000000000002', NULL, 200000, ARRAY['4511','7011','5812','4121'], ARRAY['5813','7995'],
   '[{"window_minutes": 1440, "max_amount_minor": 100000}]'),
  -- Frozen card: rules don't matter, it gets declined first
  ('d0000000-0000-0000-0000-000000000003', NULL, NULL, NULL, NULL, NULL),
  -- Sam: anything except gambling, but the company only has $40
  ('d0000000-0000-0000-0000-000000000004', NULL, NULL, NULL, ARRAY['7995'], NULL);

-- Version 1 of every card's rules (every later change adds a version; see docs/risk-rules.md)
INSERT INTO card_control_versions (card_id, version, kind, controls, note)
SELECT card_id, 1, 'live',
       jsonb_strip_nulls(jsonb_build_object(
         'per_txn_limit_minor', per_txn_limit_minor, 'monthly_limit_minor', monthly_limit_minor,
         'allowed_mccs', allowed_mccs, 'blocked_mccs', blocked_mccs, 'velocity', velocity)),
       'Demo data'
  FROM card_controls;

COMMIT;
