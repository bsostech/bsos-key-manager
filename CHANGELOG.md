# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/).

## [Unreleased]

Nothing has been released yet. The first release will be 0.0.1.

### Added

- Signing: `POST /v1/sign` accepts a 32-byte digest and signs it with the customer's own key in the HSM (PKCS#11, verified on Thales Luna). Keys are generated in the HSM and cannot be exported.
- Customer connection checks: API key, customer status, client certificate (mTLS) and source IP allowlist, with rate limits at the gateway.
- API key delivery without a person in the middle: one-time activation codes, and rotation and revocation by the customer.
- Self-service suspend: a customer can suspend its whole account with one API call.
- API key rotation and revocation check the customer's status again once they hold the customer row lock. A request authenticated just before a suspend gets `403 INSTITUTION_SUSPENDED` instead of issuing or changing a key after it.
- Sign lock: a signing address can require signatures from the customer's approvers before a request goes to the HSM. Every registered approver must sign (there is no M-of-N threshold); signatures from addresses that are not registered are ignored. Up to 10 approvers per signing address.
- Admin console: sign-in with a password and an authenticator app (TOTP), password confirmation for high-risk actions, and recovery envelopes.
- The service name shown in authenticator apps is set by `HSM_TOTP_ISSUER` in `deploy/.env` (default "BSOS Key Manager") and by `mfaIssuer` in the brand's `brand.json` for demo mode.
- Optional backup administrator: add `deploy/compose.backup-admin.yaml` to get a second account, `backup`, with the same rights as `admin` and its own password, authenticator, recovery envelopes and lockout. Removing the file revokes its credentials at the next start.
- Logs: customer API calls and an append-only log of administrator actions, with filters and CSV export.
- Notification emails: 14 kinds with editable subject and body, generated and stored in the database for your own mail system to send.
- Changing a notification email in the admin console (turning it on or off, its recipients, its subject and body, or restoring the default content) asks for the administrator's password again, like the other high-risk actions. A wrong password is logged and counts towards the lockout.
- Security notices (activation done, signing address changed, client certificate replaced, sign lock changed, API key revoked, customer suspended or resumed, contact email changed) can no longer be turned off or sent without the customer's technical contact. Changing a customer's contact email asks for the administrator's password, notifies both the old and the new address, and the old address keeps receiving security notices for a cooling-off period (`HSM_CHANGE_COOLDOWN`, default 24 hours). The console shows the configured period, which the admin API returns in the customer detail (`changeCooldownHours`).
- Replacing a client certificate, reissuing an activation code (also when resuming), turning a sign lock off and removing a sign lock address no longer take effect at once: the customer gets a "pending change" notice and the change applies after the cooling-off period. Revoking the old API keys on a reissue still happens at once. The customer can approve early through `GET /v1/pending-changes` and `POST /v1/pending-changes/{id}/approve` with its current client certificate, plus every sign lock's signature when the sign lock is on; the administrator can cancel a pending change. A reissued activation code answers `409 ACTIVATION_CODE_NOT_YET_VALID` until then. The text the sign locks sign for an early approval names what changes (the new certificate fingerprint, the signing address, the sign lock address being removed). A cancelled change, one replaced by a newer reissue, or one that no longer applies sends a "change not applied" security notice to the same recipients, and the customer list shows how many changes are pending.
- The "client certificate expiring" notice tells the customer to leave room for the cooling-off period (its length comes from the setting): a new certificate registered before the old one expires can be approved early with the old one, one registered after it expires only takes effect at the end of the period. Templates still on the old default body are updated; edited ones are left alone.
- Security notices always start with a fixed tag in the subject (such as `[憑證更換]`, "certificate replaced") and an event summary at the top of the body: what happened, the customer, the time, and the fingerprints or addresses involved (old and new client certificate, old and new signing address, sign lock addresses, revoked API keys, old and new contact email, the pending change and when it takes effect or, for a change that does not apply, when it was due and why). They are added when the email is generated, outside the template, so editing the template in the console, through the API or straight in the database cannot remove them. The template editor and preview show them.
- The administrator log keeps the subject, body and recipients of a notification email before and after each change (and on restoring the default). The log page shows the first line and opens the rest in a dialog.
- Databases: PostgreSQL and SQL Server.
- Deployment: Docker Compose files that build the images from source and start everything in order, with scheduled jobs and certificate renewal in containers. Runs on Docker, or on Podman with Docker Compose as the `podman compose` provider (`podman-compose` is no longer used); on Podman, `deploy/build.sh` builds the images from source. Scripts for running your own CA. Server private keys live in their own folder (`tls-keys/`), apart from the certificates.
- Deployment works on RHEL 9 with SELinux enforcing, including the easy-rsa 3.2.1 that EPEL ships, and the gateway on Podman keeps serving after its container restarts.
- The backend and call log maintenance refuse to start when a secret under `/run/secrets/` is a folder and name it. Podman, unlike Docker, starts the container when a secret file is missing on the host and mounts an empty folder in its place.
- The container subnet is configurable (`HSM_NET_PREFIX`, default 172.30; the database allowlist follows through `HSM_PG_HBA`), and the local scripts can run a second stack on the same machine with its own state folder, subnet, ports and project name (`HSM_LOCAL_STATE`).
- Call log maintenance (`call-log-maintenance`) runs from the backend image and no longer needs an image of its own; backups keep the same names and format. While it waits for a lock, customer API writes are held up for at most 5 seconds.
- Daily system check run by the backend: certificate and revocation list expiry, data disk usage, time sync (when `HSM_NTP_SERVER` is set) and call log partitions, shown in the console header and sent as an alert email.
- Notification emails can be sent by the backend over SMTP (off by default, `CUSTODY_MAIL_SMTP_*`): one email per recipient, retries for 24 hours, a delivery log and a test email in the console, and a delivery status in the console header. Only emails generated while sending is on are sent.
- Demo mode: the admin console with the backend, the HSM and the customer API simulated in the browser.
- Customer API documentation, an OpenAPI 3.1 specification and an example client.
- `GET /v1/ping` also returns the service version (`version`) and where the keys are stored (`keyStore`: the manufacturer, model and firmware version the HSM reported at the last health check), so a connected system can show what it is talking to.
