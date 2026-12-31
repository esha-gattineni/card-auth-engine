# Deploying the live demo

Two pieces, plus an optional third for the AI: the **API** (Java + Postgres) and the **dashboard** (a static React site). A good free or cheap setup is Railway for the API and database and Vercel for the dashboard. Any host that runs a Dockerfile and a Postgres database works the same way. Hosting dashboards change often, so check their current docs if a button has moved.

## 1. API and database (Railway)

1. Push the repo to GitHub.
2. On railway.app, create a new project and add a **PostgreSQL** database.
3. In the same project, add a service from your GitHub repo. Railway finds the `Dockerfile` and builds it.
4. In the service's variables, set:

   | Variable | Value |
   |---|---|
   | `DB_URL` | `jdbc:postgresql://${{Postgres.PGHOST}}:${{Postgres.PGPORT}}/${{Postgres.PGDATABASE}}` |
   | `DB_USER` | `${{Postgres.PGUSER}}` |
   | `DB_PASSWORD` | `${{Postgres.PGPASSWORD}}` |
   | `SIMULATOR_AUTO_START` | `true` (background swipes, so the demo is never empty) |
   | `DEMO_MODE` | `true` for a public demo. **Without it, visitors only see a sign-in form** and there's no demo data |
   | `NETWORK_API_KEY` | a long random value (`openssl rand -hex 32`), only needed to call `/network` or run the load test |
   | `CORS_ALLOWED_ORIGINS` | your dashboard's address from step 3, e.g. `https://card-auth.vercel.app` |

   Note that `DB_URL` must start with `jdbc:postgresql://`. The `postgres://...` URL that hosts show by default won't work as is.
5. Under networking, generate a public domain. Check `https://<your-api>/actuator/health` says `UP`.

On first start in demo mode, the app creates the tables and loads the demo companies and cards.

For anything other than a demo, leave `DEMO_MODE` out and set `ADMIN_EMAIL` and `ADMIN_PASSWORD` (12 to 72 characters) to create the first admin. The app refuses to start with unsafe settings and says which one. See [security.md](security.md).

## 2. AI investigator (Railway, optional)

Without this, everything else works and the AI button stays hidden.

1. In your AI provider's account, create an API key and set a low monthly spending limit.
2. In the same Railway project, add another service from the same GitHub repo. In its settings, set the **root directory** to `investigator`.
3. In the new service's variables, set:

   | Variable | Value |
   |---|---|
   | `ENGINE_URL` | your API's public address from step 1, no trailing slash |
   | `INVESTIGATOR_KEY` | another long random value, made the same way |
   | `INVESTIGATOR_MODEL` | `openai:` or `anthropic:` followed by a model name from that company's model list |
   | `OPENAI_API_KEY` or `ANTHROPIC_API_KEY` | your key from step 1 of this list |

4. Under networking, generate a public domain. Check `https://<your-investigator>/health` says `UP`.
5. In the **API** service's variables, set `INVESTIGATOR_URL` to that address (with `https://`) and `INVESTIGATOR_KEY` to the same random value.

The button now appears on each open mismatch in the Reconciliation tab.

## 3. Dashboard (Vercel)

1. On vercel.com, import the same GitHub repo.
2. Set the **root directory** to `dashboard`. Vercel detects Vite.
3. Add the environment variable `VITE_API_URL` = your API's public address, e.g. `https://card-auth-api.up.railway.app` (no trailing slash).
4. Deploy, then put the dashboard's address into the API's `CORS_ALLOWED_ORIGINS` (step 1.4) if you haven't yet.

## 4. Measure the speed (optional)

Run the load test against the deployed API:

```bash
BASE_URL=https://<your-api> NETWORK_API_KEY=<your-key> RATE=100 k6 run loadtest/authorize.js
```
