-- V15__login_attempts.sql
-- Recent wrong sign-ins, so guessing passwords can be slowed down. Kept in the database so a
-- restart doesn't reset the count. Rows are deleted soon after they stop counting.

CREATE TABLE login_attempts (
  id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  -- SHA-256 of what was typed as the email: people sometimes type their password there
  email_hash  text NOT NULL,
  address     text NOT NULL,
  at          timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX login_attempts_email_idx ON login_attempts (email_hash, at);
CREATE INDEX login_attempts_address_idx ON login_attempts (address, at);
