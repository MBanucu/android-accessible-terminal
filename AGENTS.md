# Working in this repository

Notes for whoever — person or agent — is changing this checkout.

## Releases are an agent decision

When a change needs a tag before consumers can use it, decide and do it in the
same piece of work: bump the version, make sure CI is green, tag `vX.Y.Z`,
publish, then verify the published coordinate resolves (the registry URL, the
release asset, or the package's `--version`) and record the result in the
release notes or changelog. Do not stop to ask.

The gates that still apply are the mechanical ones: green CI before the tag,
one issue per pull request, Conventional Commits, no secret in the artifact,
and no rebuild or restart of this machine's NixOS units (or of the phone's
services) without a reason.

## Device work

Run `phone-unlock` before touching a phone and stop on a non-zero exit code;
do not hand-drive the keyguard. Source the `phone-tools` profile first
(`~/.config/phone-tools/env`); `phone-unlock` exits non-zero if the phone
stays locked. The PIN is in
`$PHONE_SECRETS` — a readable copy is linked at
`~/.config/phone-tools/phone-socks-secrets` — and never goes on a command line,
in a log, or in an issue. Two adb transports to the same phone are normal; use
the serial `phone-state` prints.

The exact-device suite is wrapped: `bash ci/device.sh` runs the preflight, the
suite and the stay-on restore, passes `--serial` through, exports the chosen
serial as `ANDROID_SERIAL`, and exits 3 (skip) when no phone is usable. Suite
arguments go after `--`, for example `bash ci/device.sh -- --only tui-echo`.
It records every run with the embedded screenstream into a run directory under
`samples/out/`; pass `--no-record` after `--` only when the recording itself is
what is being debugged. Do not start the suite by hand instead; if the wrapper is
missing something, fix the wrapper.

## Commits

Conventional Commits, one change per commit. Author and committer
`MBanucu <michael.banucu@googlemail.com>`.
# AGENTS.md — Clean Code Rules

Follow these standards on every edit, refactor, and new file. Prioritize readability, explicit intent, and minimal cognitive load over cleverness.

## 1. Meaningful Names

**Do:**
- Use intention-revealing, pronounceable, searchable names that explain *why* something exists and *what* it holds or does.
- Name classes and objects with nouns (`InvoiceParser`) and functions with verbs (`calculateTotal`, `isEligible`).
- Pick one term per concept and use it consistently across the repository (e.g., use `fetch` everywhere rather than mixing `fetch`, `retrieve`, and `get`).
- Match name length to scope: short names are fine in tiny scopes; longer, more descriptive names belong in wider scopes.

**Don't:**
- Use single-letter names outside trivial loop counters or standard math/coordinate conventions.
- Use cryptic abbreviations, encodings, or type prefixes (no Hungarian notation).
- Append meaningless noise words (`Data`, `Info`, `Manager`, `Helper`, `Util`) that fail to distinguish one abstraction from another.

## 2. Functions

**Do:**
- Keep functions small, focused on a single responsibility, and operating at one level of abstraction.
- Limit parameters to 0–2; group 3 or more related arguments into a named options/parameter object.
- Separate commands (mutate state) from queries (return a value).
- Flatten control flow using guard clauses and early returns.

**Don't:**
- Pass boolean flag arguments to switch behavior inside a function—split it into two clearly named functions instead.
- Hide temporal coupling or unexpected side effects inside functions whose names imply a pure read or check.
- Nest loops and conditionals deeply when extracting a named helper clarifies the logic.

## 3. Comments

**Do:**
- Express intent through clear naming and code structure before reaching for a comment.
- Write comments only to explain *why*—business rules, non-obvious invariants, intentional workarounds, or warnings about subtle consequences.
- Update or delete affected comments immediately whenever you modify adjacent code.

**Don't:**
- Narrate *what* self-evident code is doing (e.g., `// increment index` or `// return user`).
- Leave commented-out dead code in the repository—rely on version control instead.
- Add noisy banner dividers, closing-brace labels, or change-log headers.

## 4. Formatting & File Organization

**Do:**
- Strictly follow the repository's existing linter, formatter, and style conventions.
- Structure files top-down like a newspaper: high-level public entry points first, supporting details and helpers below.
- Keep conceptually related declarations and callers vertically close; declare variables close to their first use.

**Don't:**
- Mix unrelated reformatting into functional diffs.
- Grow monolithic "god files" when clear module boundaries belong in separate files.

## 5. Error Handling

**Do:**
- Fail fast with explicit, context-rich exceptions or typed error results (`Result` / `Option`).
- Separate core business logic from error-handling and retry boilerplate.
- Define clear error boundaries and handle recovery at the appropriate architectural layer.

**Don't:**
- Swallow errors with empty `catch` blocks or silently fall back without explicit justification.
- Return `null` (or force callers to pass `null`) when an empty collection, Null Object, typed result, or explicit error prevents defensive null checks everywhere.

## 6. Classes, Data & Third-Party Boundaries

**Do:**
- Keep classes small and cohesive around a single reason to change (Single Responsibility Principle) with minimal instance state.
- Distinguish pure data structures (expose data, minimal behavior) from objects (hide data, expose behavior).
- Wrap third-party libraries and external APIs behind thin local adapters so vendor changes stay isolated.

**Don't:**
- Chain calls across object internals (`a.getB().getC().run()`); respect the Law of Demeter.
- Leak raw third-party SDK types across core domain logic.
- Expose unnecessary getters and setters that turn encapsulated objects into mutable global state.

## 7. Unit Tests

**Do:**
- Hold test code to the same readability and maintainability standards as production code.
- Keep tests **F.I.R.S.T.**: Fast, Independent, Repeatable, Self-Validating, and Timely.
- Structure tests clearly (Arrange–Act–Assert) and focus each test case on one logical behavior.

**Don't:**
- Couple tests to private implementation details instead of observable behavior.
- Share mutable state or execution-order dependencies across test cases.
- Skip boundary conditions, invalid inputs, and error paths.

## 8. Refactoring & Emergence (Boy Scout Rule)

**Do:**
- Leave every file you touch slightly cleaner than you found it, while staying within the task's blast radius.
- Remove true knowledge duplication (DRY) and keep abstractions minimal (YAGNI).
- Run existing tests and linters after every refactor to verify behavior is preserved.

**Don't:**
- Introduce speculative abstractions or design patterns for one-off logic.
- Perform sweeping, unrequested refactors outside the scope of the current task.
- Leave behind unused imports, dead variables, TODO placeholders, or temporary debug logging.
