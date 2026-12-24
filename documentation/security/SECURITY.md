# TAXPILOT AI — Security Controls

| Area | Control |
|---|---|
| Passwords | BCrypt cost 12; min 12 chars with upper, lower, digit; forced change after admin reset |
| Brute force | Per-account lockout (5 failures / 15 min) + per-IP rate limit on login and refresh |
| Sessions | 15-min JWT access token held in memory; 7-day rotating refresh token in `HttpOnly; Secure (prod); SameSite=Strict` cookie, stored as SHA-256 hash; logout revokes |
| CSRF | API is bearer-token based; the only cookie-authenticated call (`/auth/refresh`) uses `SameSite=Strict` and a custom-header check |
| Authorisation | Permission checks on every endpoint (`@PreAuthorize`); UI hiding is convenience only |
| Maker-checker | Client activation and document review refuse self-approval |
| PII | PAN and bank numbers AES-256-GCM encrypted, HMAC blind index for uniqueness, masked unless `CLIENT_PII_READ` |
| Files | Content-type sniffing, 25 MB limit, ClamAV scan, encrypted at rest, random storage keys, original name never used as a path |
| Audit | Append-only table enforced by trigger; no secrets or full identifiers in details |
| Secrets | Only from environment variables; `.env` is git-ignored; dev defaults in `.env.example` are for local use only |
| Transport | TLS terminated at the reverse proxy in staging/prod; HSTS enabled |
| Headers | CSP, X-Content-Type-Options, Referrer-Policy, frame-ancestors none |
| Logs | No request bodies, tokens or identifiers logged; request id on every line |

| Two-step sign-in | TOTP codes with one-time recovery codes; a firm can require it |
| Password reset | One-time link by email, stored as a hash; needs SMTP settings |
| Firm separation | PostgreSQL row-level security on every table with firm data; a test fails when a new table lacks it |
| Revealed identifiers | Each time a person views a full PAN or bank number, it is recorded |
| Rate limits | Counted in PostgreSQL, so several servers share them; falls back to memory |
| Key change | Values and files re-encrypted by a background job, old key kept readable until nothing uses it |
| Containers | Server runs without root, read-only, without extra privileges; the API documentation page is off |
| Backups | Encrypted to a public key (age); the server cannot read its own backups. Restore refuses to overwrite data |
| AI | Off unless the server has a key and the firm switches it on. Client, party and employee names, PAN, GSTIN, TAN, email and phone are removed before anything is sent; the records behind a finding are never sent. What was sent is stored and shown |
| AI team | Reads only, under the permissions of the person who started it. Answers must fit a fixed format; mentions of findings that do not exist are removed, amounts not in the records are flagged, urgent findings cannot be lowered or left out. 20 AI reviews per firm in 24 hours |

Limits of the name removal: a name written differently from the client's records, or the name of a person who is in no list, is not recognised.

Not done: an outside penetration test. Two-step sign-in is available but not forced by default.

Government portal passwords and OTPs are never stored.
