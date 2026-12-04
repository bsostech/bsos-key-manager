## What this changes

<!-- One or two sentences: what the change does and why. Link the issue if there is one. -->

## How it was tested

<!-- Paste the commands you actually ran and their results (type check, backend tests). For a console change, attach screenshots; for a change to sign-in or the password prompt, say which flows you walked through. Do not describe something as passing if you did not run it. -->

## AI tools

<!-- Which parts were written with an AI tool and which tool, and what you read and understood line by line. Write "None" if you used none. -->

## Checklist

- [ ] Tests added or updated for the changed behaviour
- [ ] If the customer API changed, `docs/openapi.yaml`, the customer API documentation and the demo mode (`frontend/src/mock/institution-api.ts`) are updated with it
- [ ] If dependencies were added, removed or upgraded, `third_party/` is regenerated (`python3 tools/notices/notices.py`)
- [ ] Notable changes are listed under `[Unreleased]` in `CHANGELOG.md`
