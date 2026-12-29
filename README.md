<a href="https://www.bsos.co">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/bsos-logo-dark.svg">
    <img alt="BSOS" src="docs/assets/bsos-logo-light.svg" width="200">
  </picture>
</a>

English | [繁體中文](README.zh-TW.md)

# BSOS Key Manager

BSOS Key Manager is a signing service for operators who keep blockchain private keys for their customers in their own HSM. Customers send a digest through the API and get a signature back. Keys are generated inside the HSM and cannot be exported; the service only ever sees a 32-byte digest, never the transaction.

An operator deploys one instance on its own host. Administrators use the admin console to manage customers, certificates, signing addresses and logs. Customers never sign in to the console; they only use the API.

The documentation linked below is in Traditional Chinese.

## Features

- **Signing** – `POST /v1/sign` accepts a 32-byte digest only and signs it with that customer's own key in the HSM. Building the transaction and broadcasting it stay on the customer's side.
- **Four checks on every customer connection** – API key, customer status, client certificate (mTLS) and source IP allowlist. Every call that reaches the backend is logged, whether it succeeds or not; calls the gateway rejects at the connection stage (no certificate, a revoked certificate) appear only in the gateway's log.
- **API keys never pass through a person** – an administrator issues a one-time activation code, and the customer exchanges it for an API key. The service stores only a hash. Customers rotate and revoke their keys themselves.
- **Self-service suspend** – a customer who suspects a leak can suspend its whole account with one API call, without waiting for the operator's office hours.
- **Sign lock** – a signing address can require signatures from the customer's own approvers; the request goes to the HSM only once every registered approver has signed.
- **Cooling-off period** – replacing a client certificate, reissuing an activation code, turning a sign lock off or removing a sign lock address first notifies the customer and only takes effect after a cooling-off period (24 hours by default). The customer can approve early with its current certificate (plus the sign lock signatures); a change the customer did not ask for is cancelled by the administrator.
- **Admin console** – sign-in with a password and an authenticator app (TOTP), with the password asked again for high-risk actions. Recovery envelopes cover a lost authenticator or a forgotten password. One administrator by default; an optional backup administrator with its own credentials can be turned on at deployment.
- **Logs** – customer API calls and administrator actions. The action log is append-only: it cannot be changed or deleted, which database permissions enforce. Both can be filtered and exported as CSV.
- **Notification emails** – 14 kinds, such as an expiring certificate, a changed address or unusual calls, with subject and body editable in the console; the security notices about a customer's signing ability cannot be turned off. Emails are stored in the database. With built-in sending turned on (SMTP, off by default) the backend sends them, retries when sending fails, and the console shows the delivery status of every recipient. You can instead leave it off and have your own mail system read and send them, as described under 「通知信怎麼送出去」 in [`docs/design.md`](docs/design.md); setup is under 「9. 寄出通知信」 in [`deploy/README.md`](deploy/README.md).

The full rules for each feature are in [`docs/design.md`](docs/design.md).

## How it works

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/architecture-en-dark.svg">
  <img alt="Architecture: the customer's system reaches the gateway on the operator's host over mTLS 443, and the administrator's browser over HTTPS 8443; the gateway passes the customer API, the admin API and the console pages to the backend; the backend talks to PostgreSQL, and to an HSM outside the host over PKCS#11." src="docs/assets/architecture-en-light.svg" width="720">
</picture>

The gateway checks the CA, and the backend checks which customer it is. The gateway confirms that the certificate was issued by a trusted CA, is not revoked and has not expired, then passes the whole certificate to the backend. The backend computes the fingerprint itself and compares it with the one registered for that customer. The backend trusts only requests that come from the gateway.

The HSM is reached through PKCS#11 and has been verified on Thales Luna. PostgreSQL and SQL Server are both supported; the compose files in `deploy/` use PostgreSQL.

The service is built for operators in Taiwan. Each customer is registered with its 8-digit Taiwanese business ID (統一編號), which is checked against the official checksum and must also be sent when the customer activates. Times are stored in UTC, but the console, exports and notification emails show Taipei time (UTC+8), and date filters, expiry dates and scheduled jobs are based on the Taipei calendar day. The console and the documentation are in Traditional Chinese.

## Quick start

**1. Look at the console (no backend needed)**

```bash
cd frontend
npm install
npm run dev        # http://localhost:5187
```

This is demo mode: the backend, the HSM and the customer API are simulated in the browser, and data lives in localStorage. Sign in as `admin` with the password `Sign-Demo-2026`; the first sign-in asks you to set up an authenticator. The user menu at the top right can simulate customer API calls and reset the demo data.

**2. Run the whole stack locally**

Containers start the gateway, the backend (which also serves the console pages) and the database, and a local CA and certificates are generated for you. You need Docker with Docker Compose v2, easy-rsa 3.2 or later, openssl, python3 and curl. The steps are under 「本機跑一次」 in [`deploy/README.md`](deploy/README.md).

There is no HSM on your machine, so signing, adding a customer and changing an address return `503 HSM_UNAVAILABLE`. Everything else works. To sign locally too, plug in SoftHSM (a software HSM) as described under 「本機接 SoftHSM」 in [`deploy/README.md`](deploy/README.md).

**3. Production**

A clone is enough to run it: prepare the certificates and secrets, fill in a `.env`, and `docker compose up -d --build` builds the images from source and starts everything in order, scheduled jobs included. Docker and Podman both work, and nothing ties you to a cloud provider. The steps are under 「用容器跑起來」 in [`deploy/README.md`](deploy/README.md). What containers cannot do for you and your environment has to provide (storage, firewall, time sync, auditing) is under 「主機的要求」, with a reference setup for one Linux host.

## Documentation

| Document | Contents |
|---|---|
| [`deploy/README.md`](deploy/README.md) | Deployment: containers, gateway, secrets, database auditing, scheduled jobs, backups and logs |
| [`deploy/pki/README.md`](deploy/pki/README.md) | Running your own CA (`pki.sh`): issuing and revoking client certificates, customers who bring their own CA |
| [`docs/database-setup.md`](docs/database-setup.md) | What to do when you provide the database yourself; environment variables |
| [`docs/design.md`](docs/design.md) | The rules of each feature and what in the code enforces them |
| [`docs/openapi.yaml`](docs/openapi.yaml) | OpenAPI 3.1 specification of the customer API |
| [`frontend/public/docs/institution-api.html`](frontend/public/docs/institution-api.html) | API documentation for customers, also opened from the top right of the console |
| [`docs/admin-api.md`](docs/admin-api.md) | Contract of the admin API |
| [`tools/example-client/`](tools/example-client/) | Example program that plays the customer: activates, signs and broadcasts on a test chain |

## Repository layout

| Path | Contents |
|---|---|
| `backend/` | Backend (Java 25, Spring Boot 4, Maven): customer API, admin API, database migrations, HSM layer, notification emails |
| `frontend/` | Admin console and customer API documentation (React, TypeScript, Vite), with a built-in demo mode (`src/mock/`) |
| `deploy/` | Compose files, gateway configuration, CA scripts, host scripts and scheduled jobs |
| `docs/` | API specifications and documentation |
| `tools/` | Example program, version check, script that generates the third-party notices |
| `third_party/` | License notices for third-party software and fonts |

## Development

You need JDK 25, Node.js 24 and Docker (the backend tests use Testcontainers to start PostgreSQL and SQL Server).

```bash
# Frontend
cd frontend
npm run dev          # demo mode, no backend needed
npm run dev:prod     # against a real backend: proxies /admin to http://localhost:18080 (change with VITE_BACKEND_URL); start the backend first
npx tsc -b --noEmit  # type check
npm run build        # build that talks to the backend; npm run build:demo builds demo mode

# Backend
cd backend
./mvnw test              # runs once on PostgreSQL and once on SQL Server
./mvnw spring-boot:run -Dspring-boot.run.arguments=migrate   # create or update the tables with the owner account first, see docs/database-setup.md
./mvnw spring-boot:run   # needs a database and environment variables first, see docs/database-setup.md
```

With a real backend the account is still `admin`, and the first sign-in uses the `CUSTODY_ADMIN_INITIAL_PASSWORD` set at deployment. Safari does not accept `Secure` cookies over plain http, so for local development set `custody.admin.cookie-secure` to `false`: `./mvnw spring-boot:run -Dspring-boot.run.arguments="--custody.admin.cookie-secure=false"` (writing `./mvnw spring-boot:run --custody…` passes the option to Maven itself).

Branding (name, logo, colors) lives in `frontend/src/brand/<brand>/` and is chosen at build time with `VITE_BRAND`; the default is `bsos`. The build that talks to the backend contains no demo-mode code, and the build checks this itself.

## Contributing

Bug reports and pull requests are welcome. Start with [`CONTRIBUTING.md`](CONTRIBUTING.md). Wording, code and interface conventions, how to verify a change, and what is expected when you contribute with AI tools are in [`AGENTS.md`](AGENTS.md).

Do not open a public issue for a security vulnerability; report it privately as described in [`SECURITY.md`](SECURITY.md).

## About BSOS

BSOS Key Manager is developed and maintained by [BSOS](https://www.bsos.co): Trusted Web3 Infrastructure for Stablecoin Payments and Asset Tokenization. This repository holds the core of the service. For commercial features, help with deploying it in production, or custom development, email contact@bsos.co.

## License

Licensed under the [Apache License 2.0](LICENSE). Copyright 2026 BSOS. The license does not cover the BSOS name and logo; see [`TRADEMARKS.md`](TRADEMARKS.md). Third-party software and fonts are listed in [`NOTICE`](NOTICE) and [`third_party/`](third_party/); the backend image carries a copy under `/licenses/`.
