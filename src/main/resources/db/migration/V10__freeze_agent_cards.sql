-- V10__freeze_agent_cards.sql
-- Agent cards were removed. Their budget, merchant and approval rules are no longer checked, so
-- any that are still active would turn into ordinary cards with almost no limits. Freeze them.
-- The agent_* tables and authorizations.mandate_hash stay, unused, so old records keep their history.
UPDATE cards SET status = 'frozen'
 WHERE status = 'active' AND id IN (SELECT card_id FROM agent_mandates);
