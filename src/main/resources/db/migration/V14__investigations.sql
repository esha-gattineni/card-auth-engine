-- V14__investigations.sql
-- What the AI investigator answered about a discrepancy. It is only advice: nothing here
-- changes the discrepancy or the ledger. A person still resolves it.
CREATE TABLE investigations (
  id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  discrepancy_id  uuid NOT NULL REFERENCES discrepancies(id),
  status          text NOT NULL DEFAULT 'running' CHECK (status IN ('running', 'done', 'failed')),
  asked_by        text NOT NULL,
  cause           text,
  summary         text CHECK (length(summary) <= 1000),
  -- [{"id": "network:12", "says": "..."}]: the records the answer is based on
  evidence        jsonb NOT NULL DEFAULT '[]'::jsonb,
  recommendation  text CHECK (recommendation IN ('correct_books', 'ask_network', 'note_only', 'person_must_look')),
  model           text,
  input_tokens    int,
  output_tokens   int,
  created_at      timestamptz NOT NULL DEFAULT now(),
  finished_at     timestamptz,
  CONSTRAINT done_is_complete CHECK (
    (status = 'done') = (num_nonnulls(cause, summary, recommendation) = 3)),
  CONSTRAINT finished_has_time CHECK ((status = 'running') = (finished_at IS NULL))
);

-- One answer per discrepancy, so asking twice doesn't pay twice. A failed try can be repeated.
CREATE UNIQUE INDEX investigations_once_idx ON investigations (discrepancy_id) WHERE status <> 'failed';
-- For the daily limit
CREATE INDEX investigations_time_idx ON investigations (created_at);
