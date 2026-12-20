# Spikes — Task 1 (2026-12-20, Bun 1.5.0)

Milestone-0 toolchain spikes from the Relay server plan (Task 1, Step 1).
Probe code lived under `/tmp/opencode/` and is not shipped; only the
results (and the pattern Task 6 must use) are recorded here.

## (a) `bun build --compile`: Scalar asset + libphonenumber-js `max`

**Result: PASS** — with one import-path caveat Task 6 must honor.

Probe (compiled binary, run from `/tmp` so no `node_modules` was reachable):

- Scalar standalone asset (`@scalar/api-reference@1.89.0`, probe-only
  install, ~4.9 MB `dist/browser/standalone.js`) imported with
  `with { type: "file" }` and read at runtime via `Bun.file(path)`.
  The compiled binary served it from `/$bunfs/root/standalone-*.js`
  (4,904,677 bytes read back, correct head bytes).
- `libphonenumber-js/max` (1.13.19) embedded and functional at runtime:
  `+493030901820` → DE valid, national `3030901820`; `+14155552671` →
  US valid.

Caveat: the bare subpath
`@scalar/api-reference/dist/browser/standalone.js` fails to resolve —
Scalar's `exports` map does not expose it. The relative path
`./node_modules/@scalar/api-reference/dist/browser/standalone.js`
works and embeds. **Task 6 pattern:** import the standalone asset via
that relative path (or vendor a copy), never the bare subpath; add a
module declaration for the file import if `bun check` requires it.

Binary size note: probe binary was ~159 MB (Bun runtime + Scalar 4.9 MB +
libphonenumber `max`). Size is acceptable for a self-hosted single binary;
revisit only if distribution complains.

Because this spike passed, `scripts/ci.sh` keeps the compile-smoke step:
`bun build --compile --outfile /tmp/relay-smoke src/index.ts`.

## (b) drizzle-kit CLI on the Bun / `bun check` toolchain

**Result: PASS** — no pin change needed.

- Installed: `drizzle-orm@0.45.4` (dependency), `drizzle-kit@0.31.11`
  (devDependency), latest stable via `bun add` at Task 1 time.
- Tiny probe schema + `defineConfig({ dialect: "sqlite" })`:
  `bunx drizzle-kit generate` produced the expected migration SQL.
- Direct Bun runtime also works:
  `bun ./node_modules/drizzle-kit/bin.cjs generate` → success
  ("No schema changes" on second run). The bin's `#!/usr/bin/env node`
  shebang is not a blocker either way.
- `bun check` on the schema + config files: no type errors, with **no
  `typescript` package** in server deps (Bun 1.5 `bun check` is the type
  gate, per ADR-009 addendum).

**Pin choice:** keep `^0.45.4` / `^0.31.11` as resolved by `bun add`;
Task 2 generates migrations with `bunx drizzle-kit generate`. No
downgrade, no fallback needed.
