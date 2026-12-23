-- ledger_invariants.sql
-- Proves the database itself protects the money rules.
-- Runs on top of the seed data and rolls everything back at the end.
-- Usage: make test-db   (fails loudly on the first broken rule)

\set ON_ERROR_STOP on
BEGIN;

-- 1. Seed balances are what we expect
DO $$
DECLARE bal bigint;
BEGIN
  SELECT balance_minor INTO bal FROM accounts WHERE id = 'a0000000-0000-0000-0000-000000000011';
  IF bal <> 1000000 THEN RAISE EXCEPTION 'FAIL: Acme should start with 1000000 cents, has %', bal; END IF;
  RAISE NOTICE 'PASS 1: seed balances correct';
END $$;

-- 2. A balanced hold posts and moves money from available to held
DO $$
DECLARE avail bigint; held bigint;
BEGIN
  INSERT INTO ledger_transactions (id, kind) VALUES ('e0000000-0000-0000-0000-000000000001', 'auth_hold');
  INSERT INTO ledger_entries (transaction_id, account_id, amount_minor, currency) VALUES
    ('e0000000-0000-0000-0000-000000000001', 'a0000000-0000-0000-0000-000000000011', -5000, 'USD'),
    ('e0000000-0000-0000-0000-000000000001', 'a0000000-0000-0000-0000-000000000012',  5000, 'USD');
  SET CONSTRAINTS ALL IMMEDIATE;   -- run the "must balance" check now
  SET CONSTRAINTS ALL DEFERRED;
  SELECT balance_minor INTO avail FROM accounts WHERE id = 'a0000000-0000-0000-0000-000000000011';
  SELECT balance_minor INTO held  FROM accounts WHERE id = 'a0000000-0000-0000-0000-000000000012';
  IF avail <> 995000 OR held <> 5000 THEN
    RAISE EXCEPTION 'FAIL: expected available 995000 / held 5000, got % / %', avail, held;
  END IF;
  RAISE NOTICE 'PASS 2: balanced hold accepted, balances moved';
END $$;

-- 3. An unbalanced transaction is rejected
DO $$
DECLARE rejected boolean := false;
BEGIN
  BEGIN
    INSERT INTO ledger_transactions (id, kind) VALUES ('e0000000-0000-0000-0000-000000000002', 'auth_hold');
    INSERT INTO ledger_entries (transaction_id, account_id, amount_minor, currency) VALUES
      ('e0000000-0000-0000-0000-000000000002', 'a0000000-0000-0000-0000-000000000011', -5000, 'USD'),
      ('e0000000-0000-0000-0000-000000000002', 'a0000000-0000-0000-0000-000000000012',  4999, 'USD');
    SET CONSTRAINTS ALL IMMEDIATE;
  EXCEPTION WHEN others THEN
    rejected := SQLERRM LIKE '%unbalanced%';
  END;
  SET CONSTRAINTS ALL DEFERRED;
  IF NOT rejected THEN RAISE EXCEPTION 'FAIL: unbalanced transaction was accepted'; END IF;
  RAISE NOTICE 'PASS 3: unbalanced transaction rejected';
END $$;

-- 4. Spending more than the company has is rejected (Tiny Coffee has $40)
DO $$
DECLARE rejected boolean := false;
BEGIN
  BEGIN
    INSERT INTO ledger_transactions (id, kind) VALUES ('e0000000-0000-0000-0000-000000000003', 'auth_hold');
    INSERT INTO ledger_entries (transaction_id, account_id, amount_minor, currency) VALUES
      ('e0000000-0000-0000-0000-000000000003', 'a0000000-0000-0000-0000-000000000021', -4001, 'USD'),
      ('e0000000-0000-0000-0000-000000000003', 'a0000000-0000-0000-0000-000000000022',  4001, 'USD');
  EXCEPTION WHEN check_violation THEN
    rejected := SQLERRM LIKE '%no_overdraft%';
  END;
  IF NOT rejected THEN RAISE EXCEPTION 'FAIL: overdraft was allowed'; END IF;
  RAISE NOTICE 'PASS 4: overdraft rejected';
END $$;

-- 5. Ledger history can't be edited or deleted
DO $$
DECLARE upd_rejected boolean := false; del_rejected boolean := false;
BEGIN
  BEGIN
    UPDATE ledger_entries SET amount_minor = amount_minor + 1;
  EXCEPTION WHEN insufficient_privilege THEN upd_rejected := true;
  END;
  BEGIN
    DELETE FROM ledger_transactions;
  EXCEPTION WHEN insufficient_privilege THEN del_rejected := true;
  END;
  IF NOT (upd_rejected AND del_rejected) THEN
    RAISE EXCEPTION 'FAIL: ledger history was editable (update blocked: %, delete blocked: %)',
      upd_rejected, del_rejected;
  END IF;
  RAISE NOTICE 'PASS 5: ledger is append-only';
END $$;

-- 6. Currency mismatch is rejected
DO $$
DECLARE rejected boolean := false;
BEGIN
  BEGIN
    INSERT INTO ledger_transactions (id, kind) VALUES ('e0000000-0000-0000-0000-000000000004', 'auth_hold');
    INSERT INTO ledger_entries (transaction_id, account_id, amount_minor, currency) VALUES
      ('e0000000-0000-0000-0000-000000000004', 'a0000000-0000-0000-0000-000000000011', -100, 'EUR'),
      ('e0000000-0000-0000-0000-000000000004', 'a0000000-0000-0000-0000-000000000012',  100, 'EUR');
  EXCEPTION WHEN check_violation THEN
    rejected := SQLERRM LIKE '%currency mismatch%';
  END;
  IF NOT rejected THEN RAISE EXCEPTION 'FAIL: currency mismatch was accepted'; END IF;
  RAISE NOTICE 'PASS 6: currency mismatch rejected';
END $$;

-- 7. The same network swipe ID can't create two authorizations
DO $$
DECLARE rejected boolean := false;
BEGIN
  INSERT INTO authorizations (network_auth_id, card_id, amount_minor, currency, merchant_name, mcc,
                              approved, status, held_minor)
  VALUES ('net_dup_test', 'd0000000-0000-0000-0000-000000000001', 1000, 'USD', 'Figma', '5817',
          true, 'approved', 1000);
  BEGIN
    INSERT INTO authorizations (network_auth_id, card_id, amount_minor, currency, merchant_name, mcc,
                                approved, status, held_minor)
    VALUES ('net_dup_test', 'd0000000-0000-0000-0000-000000000001', 1000, 'USD', 'Figma', '5817',
            true, 'approved', 1000);
  EXCEPTION WHEN unique_violation THEN rejected := true;
  END;
  IF NOT rejected THEN RAISE EXCEPTION 'FAIL: duplicate network_auth_id accepted'; END IF;
  RAISE NOTICE 'PASS 7: duplicate swipe ID rejected';
END $$;

-- 8. A decline can't carry a hold, and an approval can't carry a decline reason
DO $$
DECLARE rejected_a boolean := false; rejected_b boolean := false;
BEGIN
  BEGIN
    INSERT INTO authorizations (network_auth_id, card_id, amount_minor, currency, merchant_name, mcc,
                                approved, status, decline_reason, held_minor)
    VALUES ('net_bad_1', 'd0000000-0000-0000-0000-000000000001', 1000, 'USD', 'X', '5817',
            false, 'declined', 'insufficient_funds', 1000);
  EXCEPTION WHEN check_violation THEN rejected_a := true;
  END;
  BEGIN
    INSERT INTO authorizations (network_auth_id, card_id, amount_minor, currency, merchant_name, mcc,
                                approved, status, decline_reason)
    VALUES ('net_bad_2', 'd0000000-0000-0000-0000-000000000001', 1000, 'USD', 'X', '5817',
            true, 'approved', 'insufficient_funds');
  EXCEPTION WHEN check_violation THEN rejected_b := true;
  END;
  IF NOT (rejected_a AND rejected_b) THEN RAISE EXCEPTION 'FAIL: inconsistent decision accepted'; END IF;
  RAISE NOTICE 'PASS 8: decisions must be consistent';
END $$;

-- 9. Every cached balance equals the sum of its ledger entries
DO $$
DECLARE bad int;
BEGIN
  SELECT count(*) INTO bad
    FROM accounts a
    LEFT JOIN (SELECT account_id, sum(amount_minor) s FROM ledger_entries GROUP BY account_id) e
           ON e.account_id = a.id
   WHERE a.balance_minor <> COALESCE(e.s, 0);
  IF bad > 0 THEN RAISE EXCEPTION 'FAIL: % accounts have a cached balance that drifted', bad; END IF;
  RAISE NOTICE 'PASS 9: cached balances match the ledger';
END $$;

-- 10. Across the whole system, money is never created or destroyed
DO $$
DECLARE total bigint;
BEGIN
  SELECT COALESCE(sum(amount_minor), 0) INTO total FROM ledger_entries;
  IF total <> 0 THEN RAISE EXCEPTION 'FAIL: ledger sums to %, should be 0', total; END IF;
  RAISE NOTICE 'PASS 10: whole ledger sums to zero';
END $$;

-- 11. A resolved discrepancy is an audit record: it can't be edited, reopened or deleted
DO $$
DECLARE run uuid; item uuid; refused int := 0;
BEGIN
  INSERT INTO reconciliation_runs (business_date, cutoff, file_sha256, presentments, presented_minor)
  VALUES (current_date, now(), repeat('a', 64), 1, 100) RETURNING id INTO run;
  INSERT INTO discrepancies (run_id, kind, clearing_id, network_auth_id, presented_minor, booked_minor, explanation)
  VALUES (run, 'unmatched_presentment', 'c', 'a', 100, 0, 'test') RETURNING id INTO item;
  UPDATE discrepancies SET resolved_by = 'Maya', resolution_note = 'ok', resolved_at = now(), books_action = 'none'
   WHERE id = item;
  BEGIN UPDATE discrepancies SET resolution_note = 'changed' WHERE id = item;
  EXCEPTION WHEN insufficient_privilege THEN refused := refused + 1; END;
  BEGIN DELETE FROM discrepancies WHERE id = item;
  EXCEPTION WHEN insufficient_privilege THEN refused := refused + 1; END;
  IF refused <> 2 THEN RAISE EXCEPTION 'FAIL: a resolved discrepancy was changed'; END IF;
  RAISE NOTICE 'PASS 11: resolved discrepancies cannot be changed';
END $$;

ROLLBACK;
\echo 'All database invariant tests passed.'
