# TAXPILOT AI — Running it on a server

Needs Docker with 6 GB of memory (the virus scanner uses about 1.5 GB) and an HTTPS proxy in front, for example Caddy or a cloud load balancer.

1. Copy `.env.example` to `.env` on the server and fill in the keys, the first administrator and `TAXPILOT_PUBLIC_URL`. Keep a copy of
   `TAXPILOT_ENCRYPTION_KEY` and `TAXPILOT_HMAC_KEY` in a safe place: without them, backups cannot be read either.
2. On another computer run `age-keygen`. Put the public key in `BACKUP_RECIPIENT` and keep the private key off the server.
3. Set `TRUSTED_PROXY` to the address the HTTPS proxy has as seen from Docker, and `BACKUP_DIR` to a disk that is copied elsewhere.
4. Start: `docker compose --env-file .env -f deploy/compose.prod.yml up -d --build`. The screens listen on 127.0.0.1:8088.

| Task | Command (after `docker compose --env-file .env -f deploy/compose.prod.yml`) |
|---|---|
| Back up now | `exec backup taxpilot-backup now` |
| Try a restore | `run --rm -v /path/key.txt:/key:ro backup verify` |
| Restore onto a new server, before starting `backend` | `run --rm -v /path/key.txt:/key:ro backup restore <time stamp>` |

Backups run daily at `BACKUP_AT` (01:30 India time) and are kept `KEEP_DAYS` (35) days. Try a restore every month.
Database changes are applied when the server starts. Back up before every update.

**Branch protection** (repository owner, on GitHub): Settings → Rules → new ruleset for `main` and `develop`: require a pull request and
the checks `backend`, `frontend` and `browser`; block force pushes.
