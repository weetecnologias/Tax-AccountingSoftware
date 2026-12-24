# TAXPILOT AI — Testing

| Layer | Tooling | What it covers |
|---|---|---|
| Server unit | JUnit 5, AssertJ | Validators, encryption, tax arithmetic, loss set-off, file and bill reading |
| Server integration | Spring Boot Test, Testcontainers PostgreSQL | Every module from entry to approval; firm isolation; client logins refused on every staff address; row-level security on every table |
| AI team | JUnit with a stand-in for the model | Findings and amounts the model invents, instructions hidden in the records, names left in the text, a specialist that fails, permissions, another firm |
| Screens unit | Vitest | Forms, money and period arithmetic, API errors |
| Browser | Playwright, on the real containers | First sign-in, client approval by a second person, journal to trial balance, a photographed bill read by Tesseract, a test virus refused by ClamAV, GSTR-1 from invoice to portal file, AI team review and a task from it, client login, second firm, every main page on computer and phone width without console errors |
| Backups | `deploy/backup/backup.sh verify` | Restores the newest backup into a scratch database and compares it |

```
cd backend;  mvn verify            # needs Docker
cd frontend; npm test
```

Browser tests need an **empty** installation. Never point them at real data.
```
sh deploy/e2e-env.sh
docker compose --env-file deploy/e2e.env -f deploy/compose.prod.yml up -d --build --wait
cd frontend; set -a; . ../deploy/e2e.env; set +a; npx playwright test      # E2E_CHANNEL=chrome uses the installed Chrome
```

GitHub Actions runs all of these on every push and pull request (`.github/workflows/ci.yml`).

Gates: build green, tests green, no unbalanced journals, no consequential action without approval, every calculation reproducible.
