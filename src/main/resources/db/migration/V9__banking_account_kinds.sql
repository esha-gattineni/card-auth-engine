-- V9__banking_account_kinds.sql
-- New system account kinds for bank payments and card disputes.
-- (Kept alone in its own migration: Postgres won't let a new enum value be used
-- in the same transaction that adds it. V10 uses them.)

ALTER TYPE account_kind ADD VALUE IF NOT EXISTS 'payments_in_transit';
ALTER TYPE account_kind ADD VALUE IF NOT EXISTS 'external_bank';
ALTER TYPE account_kind ADD VALUE IF NOT EXISTS 'dispute_credits';
