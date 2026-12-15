# MiruSync AI Coding Guide

## Read first

Before changing code, read these project documents in order:

1. `docs/PRODUCT_SPEC.md`
2. `docs/ARCHITECTURE.md`
3. `docs/SYNC_SEMANTICS.md`
4. `docs/IMPLEMENTATION_PLAN.md`

The Android project currently uses Kotlin, Jetpack Compose, Gradle Kotlin DSL, namespace/application ID `mirujam.mirusync`, and `minSdk = 30`. Preserve these choices unless the user explicitly changes them. Check the existing version catalog before adding dependencies; use its aliases and keep dependency versions centralized.

## Product invariants

- This is a one-way transfer from selected Android folders to a remote destination. Never write, delete, move, rename, or alter source files on the Android device.
- The intended mirror mode propagates local additions, modifications, moves where safely recognized, and deletions to the remote destination. Remote-only files are not automatically imported onto the Android device.
- A missing local file is evidence of deletion only after a complete, successful scan of the applicable source scope. Permission loss, provider errors, unavailable volumes, partial scans, and cancellation must never trigger remote deletion.
- Never delete a remote file outside the app's explicitly managed destination or a record known to belong to this backup task.
- Prefer a remote recycle area and a visible dry-run/preview before destructive operations.
- Treat credentials and remote paths as sensitive. Do not log passwords, tokens, or full credential-bearing URLs.
- File enumeration and network I/O must not run on the main thread. Large files must be streamed, not loaded wholly into memory.

## Implementation workflow

- Work in small, coherent steps. Inspect the existing project before editing and preserve unrelated user changes.
- Keep UI, local source access, sync planning, persistence, and remote protocol code separated.
- Explain assumptions when a requirement is ambiguous; do not silently weaken deletion protections or source read-only behavior.
- Do not claim an Android API, SAF provider, or SMB library capability without checking its current official/library documentation and testing it against the project's supported configuration.
- Add tests for sync planning and failure cases as implementation progresses. Do not couple correctness to wall-clock scheduling.
- After code changes, report the files changed and the verification performed, including any unavailable device/NAS checks.
