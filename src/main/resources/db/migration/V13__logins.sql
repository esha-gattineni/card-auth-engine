-- V13__logins.sql
-- People sign in, and every request carries a token that says who is asking.

CREATE TABLE app_users (
  id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  email          text NOT NULL,
  name           text NOT NULL,
  -- bcrypt. NULL = no password sign-in (the demo visitors)
  password_hash  text,
  role           text NOT NULL CHECK (role IN ('issuer_admin', 'finance_admin')),
  company_id     uuid REFERENCES companies(id),
  created_at     timestamptz NOT NULL DEFAULT now(),
  -- The bank's own staff see every company; a finance admin always belongs to exactly one
  CONSTRAINT role_matches_company CHECK ((role = 'issuer_admin') = (company_id IS NULL))
);

CREATE UNIQUE INDEX app_users_email_idx ON app_users (lower(email));

CREATE TABLE app_sessions (
  -- SHA-256 of the token: someone who reads this table still can't sign in
  token_hash  text PRIMARY KEY,
  user_id     uuid NOT NULL REFERENCES app_users(id) ON DELETE CASCADE,
  expires_at  timestamptz NOT NULL,
  created_at  timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX app_sessions_expiry_idx ON app_sessions (expires_at);

-- Who resolved a discrepancy is now the signed-in person. resolved_by keeps the name as it was then.
-- NULL only on decisions made before logins existed.
ALTER TABLE discrepancies ADD COLUMN resolved_by_user uuid REFERENCES app_users(id);
