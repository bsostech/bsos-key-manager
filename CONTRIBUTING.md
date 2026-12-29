# Contributing

Thanks for your interest in BSOS Key Manager. Bug reports, fixes, documentation and ideas are all welcome.

Please follow the [Code of Conduct](CODE_OF_CONDUCT.md). Security issues go through the [security policy](SECURITY.md), not public issues.

## Before you start

- **Bugs:** open an issue with the bug report form. Include versions and steps to reproduce.
- **Features or larger changes:** open an issue first and describe the problem you want to solve. Agreeing on the approach before you write code saves both of us time.
- **Small fixes** (typos, docs, an obvious bug): a pull request on its own is fine.

Issues and pull requests can be written in English or Traditional Chinese.

## Development setup

You need JDK 25, Node.js 24 and Docker. The backend tests use Testcontainers to start PostgreSQL and SQL Server, and run once on each. `deploy/pki/test.sh` (offline test of `pki.sh`) needs easy-rsa 3.2 or later and openssl. `deploy/host/test.sh` (test of the cloud check in `host/install.sh`) and `deploy/host/test-setup.sh` (test of its secrets folder handling, and of the `.env` permission check) need Docker.

```bash
# Build and test
(cd backend && ./mvnw test)
(cd frontend && npm install && npm run build && npm run build:demo && npm run check:phone)
(cd tools/example-client && npm install && npm test)
deploy/pki/test.sh
deploy/host/test.sh
deploy/host/test-setup.sh
tools/check-version.sh

# Admin console in demo mode, no backend needed: http://localhost:5187
(cd frontend && npm run dev)
```

Demo mode accepts `admin` with the password `Sign-Demo-2026`.

If Testcontainers cannot find Docker because its socket is not in the default place, point `DOCKER_HOST` at it.

To run the whole stack with Docker Compose, see [`deploy/README.md`](deploy/README.md). To run the backend on its own against your database, see [`docs/database-setup.md`](docs/database-setup.md).

## Making a change

[`AGENTS.md`](AGENTS.md) holds the conventions for wording, code and the interface, and applies to changes made by people as well as by AI tools. Read it before you start. The points that most often matter:

- **Language:** interface text, code comments and the documentation under `docs/` and `deploy/` are in Traditional Chinese; keep to the fixed terms listed in `AGENTS.md`. The files written for contributors on GitHub (`README.md`, this file, `CHANGELOG.md` and the templates) are in English. `SECURITY.md` and `TRADEMARKS.md` have both languages, English first; change both parts together. `README.md` and `README.zh-TW.md` say the same thing, so change both.
- **Customer API changes:** when the backend's behaviour changes, three other places must change with it: `docs/openapi.yaml`, the customer API documentation (`frontend/public/docs/institution-api.html`) and the demo mode (`frontend/src/mock/institution-api.ts`).
- **Database migrations** that have been released are never edited, comments included; add a new one. PostgreSQL and SQL Server each have their own set, and both need the change.
- **Dependencies:** when you add, remove or upgrade one, regenerate the third-party notices with `python3 tools/notices/notices.py` and commit the result.
- **Tests:** add or update tests for the behaviour you change. A bug fix should come with a test that fails without it. Check a console change in the browser, not only with the type checker.
- **Changelog:** add a line under `[Unreleased]` in `CHANGELOG.md` for anything a deployer or a customer would notice.
- **Version:** leave `VERSION` alone; maintainers change it at release time.
- Keep a pull request to one change. Unrelated fixes go in separate pull requests.

## Commit messages

```
type(scope): short summary

A body in plain prose saying what was wrong or missing and why this
change is the right fix.
```

`type` is the kind of change, for example `feat`, `fix`, `docs`, `refactor`, `test`, `build` or `chore`. `scope` is optional and names the area you changed, for example `frontend`, `backend` or `deploy`. The summary can be in English or Traditional Chinese. Use the same form for the pull request title.

Do not leave tool footers in commit messages or pull request descriptions: no `Co-Authored-By` line for a tool, no "Generated with" text, no links to a chat session.

## Contributions made with AI tools

You may use AI tools to write code and documentation. Whoever submits the change is fully responsible for it, and it is reviewed to the same standard as hand-written work. In the pull request description, say which parts were written with an AI tool, which tool, and what you read and understood line by line. Paste the commands you actually ran and their results; do not describe something as passing if you did not run it. The full rules are under 「AI 輔助的貢獻」 in `AGENTS.md`.

## How pull requests are merged

Continuous integration runs the backend tests, the frontend builds, the example client's tests, `deploy/pki/test.sh` (offline test of `pki.sh`), `deploy/host/test.sh` (cloud check in `host/install.sh`), `deploy/host/test-setup.sh` (secrets folder and `.env` permission check) and the version check on every pull request. A maintainer reviews the pull request and may ask for changes, then merges it once it is approved and the checks pass.

## License

By contributing, you agree that your contributions are licensed under the [Apache License 2.0](LICENSE).
