# TAXPILOT AI

**Your Intelligent Accounting & Tax Department** — an AI-assisted accounting, GST, income-tax and compliance
platform for Indian accounting operations.

Current status: accounting, GST, income tax, TDS, client portal and firm administration are built. Nothing is filed with a government portal
directly, and the starting tax rules need a tax expert's approval. See [PROGRESS.md](PROGRESS.md) and [documentation/BACKLOG.md](documentation/BACKLOG.md).

| Part | Stack | Folder |
|---|---|---|
| API | Java 21 bytecode, Spring Boot 4.1, PostgreSQL 17, Flyway | `backend/` |
| Web app | React 19, TypeScript, Vite, Tailwind CSS, React Query, React Hook Form, Zod, Recharts | `frontend/` |
| Local infra | Docker Compose (PostgreSQL; optional MinIO and ClamAV) | `docker-compose.yml` |

## Run locally

Prerequisites: JDK 21+ (25 works), Maven 3.9+, Node 22+, Docker Desktop.

1. Create your local secrets file once (it is git-ignored):
   copy `.env.example` to `.env` and fill in the keys as described inside it.
2. Start PostgreSQL:
   ```
   docker compose up -d postgres
   ```
3. Start the API (http://localhost:8080; migrations run automatically; the first admin is created from `.env`):
   ```
   cd backend
   mvn spring-boot:run
   ```
4. Start the web app in a second terminal (http://localhost:5173):
   ```
   cd frontend
   npm.cmd install
   npm.cmd run dev
   ```
   Your browser opens automatically. On Windows, use `npm.cmd` in PowerShell: plain `npm` is blocked when
   script execution is disabled ("running scripts is disabled on this system").
5. Sign in with `TAXPILOT_ADMIN_EMAIL` / `TAXPILOT_ADMIN_PASSWORD` from `.env`. You will be asked to change the
   password at first sign-in.

API documentation (dev): http://localhost:8080/swagger-ui.html · OpenAPI JSON: http://localhost:8080/api/v1/openapi

## Tests

```
cd backend;  mvn verify      # Docker must be running
cd frontend; npm test
```

## Documentation

Start with the [user guide](documentation/USER-GUIDE.md): logins, where rates are changed, and each workflow.
- [Running on a server](documentation/DEPLOYMENT.md)
- [Architecture](documentation/architecture/ARCHITECTURE.md) · [Database / ERD](documentation/database/ERD.md)
- [Product requirements](documentation/prd/PRD.md) · [Phase 1 SRS](documentation/srs/SRS-Phase1.md)
- [API contracts](documentation/api/API-Phase1.md) · [UI/UX](documentation/ui-ux/UI-UX.md)
- [Security](documentation/security/SECURITY.md) · [Testing](documentation/testing/TESTING.md)

## Branches

All work happens off `develop`. Nothing is pushed straight to `main`, which holds production releases only.
See [BRANCHING.md](BRANCHING.md).
