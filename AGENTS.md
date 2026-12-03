# Repository Guidelines (`AGENTS.md`)

This repository is a **highly individualised fork of Square**, tailored for a single user and a single target device (**Google Pixel 9a**, Android 15+ / API 35+, `arm64-v8a`, English-only, Spotify-only with both `librespot`/WebSdk and `Soloist`, and Equalizer-only DSP). See [features/removed-features.md](features/removed-features.md) for the exact scope stripped from upstream Square.

## Branching & Commit Rules

- **Work on `master` only.** Do not create or work on separate feature branches.
- **One commit, one feature.** Keep every commit atomic and scoped to a single feature, fix, or change.

## Pre-Push Review & Approval Workflow

Before pushing any work to `origin/master`, always follow these steps in order:

1. **Review** the uncommitted changes for:
   - **Minimalism** — no unnecessary abstractions, fallback paths, unused dependencies, or non-target device/locale/source support.
   - **Correctness** — logic, edge cases, build configuration, and tests/verification match intent.
   - **Cleanliness** — no dead code, unused imports, orphaned resources/strings, debug leftovers, or stale comments.
2. **Apply** every improvement from the review. If substantive changes were made, run a follow-up review pass until clean.
3. **Verify** relevant tests and build succeed locally (e.g. `./gradlew :app:testReleaseUnitTest :app:assembleRelease` for code/build changes).
4. **Commit** the verified changes on `master` (`one commit, one feature`).
5. **Ask before pushing.** Present a concise summary of the commit and review findings to the user and wait for explicit approval before executing `git push`.
