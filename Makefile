DB_EXEC = docker compose exec -T db psql -v ON_ERROR_STOP=1 -q -U cardauth -d cardauth

.PHONY: help up down run test dashboard run-with-ai investigator test-investigator eval db-reset db-migrate db-seed test-db psql loadtest

help:          ## list commands
	@grep -E '^[a-z-]+:.*##' $(MAKEFILE_LIST) | awk -F':.*## ' '{printf "  make %-17s %s\n", $$1, $$2}'

up:            ## start Postgres
	docker compose up -d --wait

down:          ## stop everything
	docker compose down

run: up        ## start the API on :8080 with the demo data (creates tables on first start)
	DEMO_MODE=true NETWORK_API_KEY=local-network-key ./mvnw spring-boot:run

run-with-ai: export INVESTIGATOR_URL = http://localhost:8090
run-with-ai: export INVESTIGATOR_KEY = local-investigator-key
run-with-ai: run ## like run, with the AI button on (start `make investigator` too)

investigator: investigator/.venv ## start the AI investigator on :8090 (needs INVESTIGATOR_MODEL and your AI key)
	cd investigator && ENGINE_URL=http://localhost:8080 INVESTIGATOR_KEY=local-investigator-key \
		.venv/bin/uvicorn app:app --port 8090

dashboard:     ## start the dashboard on :5173, reachable from phones on your Wi-Fi (run `make run` first)
	cd dashboard && npm install && npm run dev -- --host

test:          ## run all Java tests (Docker must be running)
	./mvnw test

investigator/.venv: investigator/requirements-dev.txt investigator/requirements.txt
	python3 -m venv $@ && $@/bin/pip install -q -r $< && touch $@

test-investigator: investigator/.venv ## test the AI investigator with a stand-in model (free)
	cd investigator && .venv/bin/python -m pytest -q

eval: investigator/.venv ## score the AI investigator with the real model (costs money)
	cd investigator && .venv/bin/python -m evals.run

db-reset:      ## wipe the database, rebuild tables, load demo data
	docker compose down -v
	docker compose up -d --wait
	$(MAKE) db-migrate db-seed

db-migrate:    ## create/update tables without starting the app
	./mvnw -q flyway:migrate

db-seed:       ## load demo companies and cards (into an empty database)
	$(DB_EXEC) < src/main/resources/db/demo/seed.sql

test-db:       ## prove the ledger rules hold (run right after db-reset; rolls back, safe)
	$(DB_EXEC) < db/tests/ledger_invariants.sql

psql:          ## open a SQL shell
	docker compose exec db psql -U cardauth -d cardauth

loadtest:      ## fire fake swipes at the running API (needs k6 installed)
	k6 run loadtest/authorize.js
