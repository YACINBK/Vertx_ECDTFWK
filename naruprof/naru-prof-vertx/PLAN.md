# naru-prof-vertx: delivery plan

Status: **agreed scope** (2026-11-23). It follows [REVIEW.md](REVIEW.md). `/demo` stays as a dev-only page with no
further investment.

**Ground rule:** we implement the work **exactly as described** in [the assignment](implementation-prompts/02-naru-prof-vertx.md),
the [integration contract](implementation-prompts/contracts/integration-v1.md) and the
[route inventory](implementation-prompts/contracts/learnharness-routes.md). The other module teams build against
those same documents, so we propose **no contract changes now**. Cross-module details are collected in §5 and
discussed when the four modules are integrated.

## 0. Ground truth that shapes the plan

| Fact (verified) | Consequence |
|---|---|
| NARU, Kong and Ditto have **no implementation yet**. | Everything is tested against stand-in peers. The real peers are swapped in later through config only. |
| The original LearnHarness Next server implements **all 46 routes exactly**. It is the compatibility baseline. | We use it as a **reference peer** behind Vert.x for route-by-route fidelity evidence now. |
| Only 4 renderer files import the old backend; 0 server actions. | Renderer adaptation is bounded and mechanically checkable. |
| Their data is fully available from **existing public routes**: `GET /api/chats/{id}` already returns `turnInFlight`, `turnError` and `compacting`. Theme boot = `GET /api/settings` (`appearance`) + `GET /api/themes` + the pure `src/core` functions (`resolveTheme`, `themeVars`, `effectiveColors`). | No new endpoint is needed. The renderer credential's allow-list (settings, themes, chats/{id}) already matches. |
| Electron: 14 `.cjs` files. `main.cjs` spawns the Next standalone server and injects `x-learnharness-desktop`. `puppeteer-core` and Node are present. | Desktop work re-points startup to Kong's launcher origin; Puppeteer is the test browser. |

## 1. Strategy: one contract suite, three peers

```
 public req → Vert.x facade → [ A. ScriptedNaruPeer ] deterministic edge cases (splits, failures, timing)
                            → [ B. Reference peer   ] original LearnHarness `next start` = fidelity truth
                            → [ C. Real NARU        ] at integration: config swap, same tests
```
- Fidelity tests through peer B send requests **without `Origin`/`Sec-Fetch-Site`** (non-browser writes, which the
  source allows). The origin and capability policy is already proven at the Vert.x boundary by `PublicAccessPolicyTest`.
  So the reference peer runs unmodified.
- Recorded peer-B responses are kept as golden files: our regression baseline, and a useful artifact at integration time.

## 2. Choices internal to Vert.x (taken directly from the assignment text)

| Choice | Source clause |
|---|---|
| Vert.x enforces the source's per-route upload limits while the body streams. Checking the source gave five request-body limits: import 26 MiB, documents 26 MiB, subscriptions 16 KiB, custom provider 64 KiB, graph sources 64 KiB (answered 400). The documents file and converted-markdown limits are decisions NARU makes after reading. | "Bound uploads as they stream and retain the source's per-route limits" |
| Forward the raw query string verbatim (no decode/re-encode). | "ordered query values" |
| The adapted renderer lives in `naru-prof-vertx/learnharness/`; the original checkout stays read-only. | "Ship working renderer … within this module"; "Use the original checkout as a read-only baseline" |

## 3. Phases, in order

Size: S ≈ one working session, M ≈ 2–3, L ≈ 4+. "Done" = exit criteria green in **5 consecutive** clean runs.

### Phase 1: Contract-fidelity harness (M) *(foundation)*: **DONE 2026-11-23**

Delivered:
- `reference/ReferencePeer`: the pristine baseline (from the original archive, built by `scripts/reference-peer.sh`) runs as the production standalone server on an ephemeral port, with an isolated data/auth home; the whole process tree is stopped after the test.
- `reference/ScriptedModel`: a gated OpenAI-compatible model behind the baseline's custom provider, so real turns are deterministic.
- `ReferenceCoreParityTest` (4 tests): a 22-step core scenario run against the baseline directly and through Vert.x, with every answer identical. Plus a live turn (200, 409 overlap, partial before settlement, single `agent_end` + `[DONE]`), the two-window detach/reattach milestone **on the real original backend**, and named events on `/api/events`.
- `ReferenceInventorySweepTest`: all 46 inventory rows (from the contract file itself) × declared methods + one undeclared method = **110 calls, all identical through Vert.x**.
- Golden transcripts in `src/test/resources/golden/` (normalised: ids, times, ports, peer paths, build hashes).
- Raw query forwarding (byte-exact, malformed escapes included).
- Run: `mvn -Preference test -Dreference.node=<node ≥ 20>` (≈ 7 s). The default `mvn test` excludes these tests.

Findings fixed while doing it:
1. **Private-hop context (corrects REVIEW #3).** Handler-level checks (custom-provider, subscriptions, claude-code) compare `Origin` with the original `Host`/scheme and read `x-learnharness-*`. The Kong and NARU prompts both rely on that context reaching the ported handlers. Vert.x now forwards the original `Host`, `Origin`, `Sec-Fetch-Site`, `x-learnharness-*` and the gateway's `X-Forwarded-Proto`, and strips only caller credentials, untrusted forwarding metadata and hop-by-hop headers.
2. A capturing group in the `/api` route regex made Vert.x Web decode the query and answer **400 itself** on a malformed escape; it is now non-capturing.
3. `X-Forwarded-Proto` from a renderer caller is dropped (only the gateway's is trusted).

Baseline facts for later phases: the baseline flushes `/api/events` headers only with its first frame; live turns end with `agent_end` + `[DONE]` (`turn-settled` is the idle sentinel and a bus event); `DELETE /api/chats/{id}` requires `?mode=`.

Original Phase 1 scope:
- `ReferencePeer` fixture: boots the original LearnHarness (`next start`, ephemeral port, isolated temp data dir,
  browser-only mode, no model keys), with readiness and teardown.
- Raw query forwarding.
- Golden recorder (status, filtered headers, normalised body) → `src/test/resources/golden/`.
- Parameterised route test: each inventory row × declared methods, plus one undeclared method (explicit refusal).
- **Exit:** the core routes are green through Vert.x vs peer B: chats CRUD, `POST /api/chat` (200 / 409 / 503 missing models),
  `GET /api/chats/{id}/stream`, `POST /api/activity/abort`, `GET /api/events`.

### Phase 2: Full route inventory and upload bounds (L): **DONE 2026-11-24** (all 5 groups)

**Group 3: binary and assets.** `ReferenceBinaryRoutesTest`, 15 steps byte-identical through Vert.x:
- plugin assets, including a 382 KB built worker file that matches the file on disk, and HEAD;
- escaped-slash and escaped-traversal catch-all paths, which the source refuses with 400/405 and Vert.x relays unchanged;
- the Markdown export, whose Unicode title becomes the attachment filename;
- the image-snapshot refusals.

**Group 4: settings and configuration.** `ReferenceSettingsRoutesTest`, 44 steps identical:
- keys (refusals only), the STT no-key 503, models;
- all 9 settings sections, each written back with its current value;
- prompt overrides, including a segment with an escaped slash that the source decodes a second time;
- themes, subscriptions and Claude Code, where the handler-level origin checks pass through Vert.x because the original context is carried;
- the custom provider: stale 409, 415, disconnect.

Safety: no provider or Deepgram key is ever saved, so no external call is possible.

**Group 5: graph, activity and plugins.** `ReferenceGraphActivityPluginsTest`, 31 steps identical:
- graph reads and writes, a notes import, then source listing and deletion;
- activity and abort, search;
- the plugin catalog, enable/disable and call;
- the documents route's explicit method handling (OPTIONS 204, GET 405).

It runs without a model so the background extraction settles identically on both baselines.

**Fifth upload limit found:** `/api/graph/sources` (64 KiB, answered **400** as an input error). A full scan of the source's bounded readers shows exactly five; `UploadLimits` now has all five, each with its own status, and baseline parity covers the exact limit and limit+1.

Still open after Phase 2, needing scripted scenarios beyond Vert.x's own concerns:
- the image-snapshot *success* path (minted only by the teacher-phase `show_image` tool);
- the documents 26 MiB bound on the baseline (no core plugin has document conversion enabled);
- graph content from a real extraction, and the desktop attached-path import (integration with NARU).



**Group 1: streams.** `ReferenceStreamRoutesTest` (5 tests) runs against the baseline directly and through Vert.x:
- side-chat and steer refusals, with identical answers (golden `stream-routes-refusals.json`);
- the side answer streams as NDJSON with a partial before `done`, **survives its only view closing**, and settles once;
- only `…/stop` ends a running side answer (200, then 409; golden `stream-routes-side-stop.json`);
- steer during a live turn returns 200;
- the idle `/api/events` stream stays open through Vert.x past the source's 25 s `: ping`.

**Group 2: uploads and bounds.**
- `UploadLimits` holds the source's four limits: import 26 MiB, documents 26 MiB, subscriptions 16 KiB, custom-provider 64 KiB, each refused when bytes are strictly greater.
- Vert.x relays up to and including the chunk that crosses the limit, so NARU gives the source's own answer (which may be a 403/415 decided before size). It then stops reading.
- If NARU stays silent for `upload-refusal-grace` (2 s), Vert.x resets the private request and returns the source's exact 413.
- Tests: `UploadBoundsTest` (6) and `ReferenceUploadParityTest`, which sends at-limit and limit+1 bodies to all four routes on the real baseline with identical answers (golden `upload-limits.json`).
- Mutation-checked: disabling the bound makes the silent-peer test fail.

Defects found and fixed in group 2:
1. **Private-hop request desync (serious).** When the peer answered before reading an upload, Vert.x's `send(ReadStream)` *ended* the private request with a short body. The pooled connection was then reused mid-body, and the peer read the next request as the rest of the previous one (seen on the real baseline: the next POST failed after 6 s). Fixed: a failed or abandoned body now **resets** the private request. The regression test `earlyAnswerNeverDesynchronisesThePrivateConnection` and the baseline test both fail with the old behaviour (verified).
2. **Response lost on early answer.** Closing a socket with unread input makes the kernel send a reset that can destroy the answer. Fixed: answers that start before the body is fully relayed carry `Connection: close`; Vert.x drains the rest for up to 5 s, then closes (the source's Node server drains too).
3. `NARU keep-alive timeout` 4 s (below Node's 5 s idle close). This is defensive; it was *not* the cause of finding 1.

Open in group 2: the documents route on the baseline answers 409 "Plugin is disabled or unavailable" before reading, so its 26 MiB bound is proven only with scripted peers. Prove it on the baseline with an enabled document-capable plugin in group 5. The desktop attached-path variant of notes import is also still to cover.

Original Phase 2 scope:
In risk order, each with peer-B parity, scripted edge cases and a golden file:
1. **Streams:** `/api/events` (25 s heartbeat), `/api/chats/{id}/stream`, side-chats GET/POST/PATCH + `…/stop`, `…/steer`.
2. **Multipart and uploads:** `/api/graph/import`, `/api/plugins/[id]/documents/markdown` (7 methods, streamed), `/api/graph/sources`.
   Streaming byte counter in the request bridge; exactly-at-limit and limit+1 tests; prove no full-body buffering.
   The attached desktop path and the uploaded notes file follow different contracts: test both.
3. **Binary and assets:** chat images, `/api/plugins/[id]/assets/[...file]` (escaped catch-all segments), chat markdown.
4. **Settings and configuration:** keys, models, custom-provider, settings sections and prompts catch-all, themes, STT token, subscriptions (+browser), claude-code.
5. **Graph, activity and plugins:** graph GET/status/costs/positions/render-settings/nodes/coverage, search, jobs, activity, plugins list/install/call/update.
- **Exit:** 46/46 rows green on peers A+B; method refusals verified; upload bounds verified.

### Phase 3: Streaming hardening and performance evidence (M): **DONE 2026-11-25**

`StreamingResilienceTest` (6 tests, scripted peer, default suite; 5 consecutive green runs, 67 tests in total):
- **Slow consumer:** while the client is paused, the peer wrote **0 bytes** in the second paused second. In-flight depth ≈ 8–9 MiB out of a 256 MiB stream; drain ≈ 530 MiB/s. Mutation-checked: removing the bounded queue's pause fails the test.
- A client leaving mid-stream releases a peer that is actively writing.
- **Slow producer:** each frame arrives as written (p95 ≈ 2.6–4.3 ms; the first frame arrives before the last is written).
- An error frame followed by settlement is relayed byte-exact and in order.
- **40 reattach-versus-settlement races:** each view settles exactly once with one `[DONE]`.
- **Isolation:** with 4 stalled streams, admission p95 ≈ 1.2 ms (vs ≈ 1.7 ms quiet).

Evidence in `evidence/phase3/timings.json`; the handoff for Kong is in **`docs/kong-handoff.md`** (run commands, the headers Vert.x expects, streaming routes, measured timings, failure behaviour, upload limits, and the desktop launcher interface). The 25 s heartbeat and reattach after settlement were already covered in Phase 2.

Original Phase 3 scope:
- Slow upstream, slow downstream (write-queue-full → upstream pause, bounded memory), early EOF, disconnect mid-chunk.
- Reattach before/during/after settlement; an error frame followed by settlement; idle finite stream vs long-lived events stream.
- Isolation: a stalled chat never delays another chat's admission or stream beyond a recorded budget.
- Fixture timings and launcher arguments for Kong (`docs/kong-handoff.md`).
- **Exit:** bounded heap under a large slow-consumer stream; isolation p95 recorded.

### Phase 4: Resilience and operations (S–M): **DONE 2026-11-25** (approved plan; per-route deadline chosen)

- **NARU breaker** (`NaruHttpClient` + `PeerCircuitBreaker`): it counts only transport failures with no response (connect refused or timeout, reset before headers). Threshold 5, then open 5 s, then one half-open probe. An abandoned probe frees its slot (`onAbandoned`). HTTP answers and mid-stream failures never count.
- **Retry:** once, GET/HEAD only, and only when no connection could be made (no byte sent).
- **Per-route header deadline** (`VertxHttpServer.LONG_ROUTES`): 30 s on quick routes; none on streams and long routes.
- **Graceful shutdown:** readiness 503 at once; new `/api` requests get `503 facade_shutting_down` with `Connection: close`; finite requests in progress may finish within `shutdown-grace` (10 s); then the listener closes and resets streams.
- **`logback-spring.xml`:** access log at INFO; Netty and Vert.x at WARN; no bodies.
- **Defect found by the redaction test and fixed:** a stream reset after headers was never access-logged (a reset fires no end/close handler). The access-log hook is now called explicitly on every reset.
- Tests:
  - `ResilienceTest` (8): retry, mutation not retried, breaker open → fail fast → probe → recover, answers and mid-stream failures never trip it, quick-route deadline vs long route, twin outage never slows learning routes (p95 < 200 ms), NARU down and both down keep the documented codes, graceful shutdown.
  - `LogRedactionTest` runs the shipped Logback config: 12 secrets, paths and tokens never appear, and every exchange is logged exactly once.
  - Mutation-checked: disabling the retry, the breaker, the deadline or the drain wait, or logging the concrete URI, each fails its test.
- Suites: 76 default (5 consecutive green), 14 reference green.

Original Phase 4 scope:
- NARU deadlines and breaker for finite routes only (never mid-stream). Retry safe reads only before the first byte.
- Twin contract tests against a scripted twin fixture (200 / 404 / 503 / slow / wrong profile).
- `logback-spring.xml`; redaction tests (no bodies, learner paths, keys or query values in logs).
- Graceful shutdown drains streams within a bound.
- **Exit:** NARU-down / twin-down / both-down keep the documented status codes; a twin outage never touches learning routes.

### Phase 5: Renderer adaptation (L): **DONE 2026-11-25** (core 2026-11-24, leftovers and two-window evidence 2026-11-25)

Delivered in `learnharness/` (10 files changed and 3 new vs the pristine baseline):
- `lib/facade-reads.ts`: the four entry points read through Vert.x with `RENDERER_TO_VERTX_TOKEN`. Each value is the same one the pages read in-process (`GET /api/settings` → settings record; settings + `GET /api/themes` → theme boot via the same `src/core` functions; `GET /api/chats/{id}` → record + `turnInFlight`/`compacting`/`turnError`). No contract change: these are the existing routes the renderer credential is limited to.
- `app/layout.tsx` (falls back to the Default theme if the facade is down, so the error page still renders), `app/page.tsx`, `app/chat/new/page.tsx`, `app/chat/[id]/page.tsx` (404 → `notFound()`).
- `instrumentation.ts`: it **no longer starts the legacy plugin host** in the renderer (it used to run a second backend inside the renderer). Backend plugins are NARU's.
- `proxy.ts`: refuses **all** `/api` (including the documents route the original exempted) with 404, after first applying the original policy unchanged (defence in depth: refused callers still get the original 403).
- `eslint.config.mjs`: an import-law zone forbids src/server, store and agent in pages, `lib`, the proxy and instrumentation (only the pure `desktop-access.ts` policy is allowed). Mutation-checked.
- Tests: the 9 named suites pass, 156/156. In the full suite (5326 tests) the only failures are pre-existing ones that fail identically on the untouched baseline (environmental). 6 assertions were adapted where the original asserted the old boundary (an `/api` request passed through to a renderer handler, or the documents-route Proxy exemption); each adapted test fails against the original `proxy.ts` (verified).

Evidence (`scripts/naruprof-renderer-evidence.mjs`; output in `evidence/phase5/`): Electron's Chromium driven by Puppeteer under xvfb, with the browser going through a single-origin stand-in to Vert.x and the NARU stand-in, and the renderer's legacy data directory **unreadable (000)** for the whole run. 14 checks, 5 consecutive green runs:
- SSR first-paint dark theme (class and inline variables);
- direct navigation;
- unknown chat 404;
- the renderer refusing `/api`;
- the open window showing the first streamed frame **before** completion, then the settled answer;
- a reload showing exactly one copy;
- the client hydrating through the facade;
- the legacy directory never written.

Before/after render timings are recorded: median about 6 ms → about 13–15 ms (two extra local hops).

**Phase 5 leftovers DONE 2026-11-25** (user choices: submit through the real UI; renderer-only evidence = code block rendering). The same harness now runs a **scripted real lesson**: `probe_done` → the teacher's auto-started turn → `plan_init` → `coding_question` (the enabled coding-questions plugin).
- The pending question shows (probe assessment, plan, card) and **survives a reload**.
- It opens in the plugin's **CodeMirror "Code answer" editor**; the learner's code is entered there and **Submit answer** is clicked in the window.
- The plugin's own tests run on the NARU stand-in (**TESTS PASSED**) and the teacher's feedback streams in.
- After a reload the question is answered (no pending card) and the feedback appears **exactly once**.
- A streamed answer renders a **highlighted code block** and **KaTeX** maths.

Evidence: screenshots 5–9 in `evidence/phase5/`; 25 checks, 5 consecutive green runs.

**Two-window milestone, rendered (2026-11-25, pre-integration audit).** The same harness opens two windows on one chat:
- both show the lesson mid-stream;
- window A disconnects (its streams close) while B keeps receiving;
- A reconnects before settlement and catches up on the part it missed;
- both settle with exactly one copy of every part, and still do after a reload.

7 checks; the harness now has 32 checks, screenshots 10–13.

Still open in Phase 5: the Next.js advisory decision for the shipped renderer (§5).

Original Phase 5 scope:
*Can start right after Phase 1 and interleave with Phase 2.*
- `lib/facade-reads.ts` (`server-only`): typed reads via `VERTX_URL` + `RENDERER_TO_VERTX_TOKEN`.
  - `app/layout.tsx`: `/api/settings` + `/api/themes` → theme boot via `src/core`.
  - `app/page.tsx` and `app/chat/new/page.tsx`: `/api/settings`.
  - `app/chat/[id]/page.tsx`: `/api/chats/{id}` (404 → `notFound()`) + `/api/settings`.
- Old backend unreachable from pages: ESLint `no-restricted-imports` for `@/src/server` outside `app/api`; a build check;
  and a test run with the legacy data dir unreadable.
- The renderer's own `app/api/*` must never be served (Kong sends `/api` to Vert.x); add a guard that refuses direct hits.
- Run the 9 named suites (`session-core`, `turn-recovery`, `server-events`, `browser-api-access`, `desktop-api`,
  `plugin-document-browser-access`, `side-thread-stream`, `dictation-flow`, `page-surface-integration`), then `npm test`.
- Puppeteer evidence: first-paint theme, direct navigation, plugin question → submit → reload, first stream frame before completion, before/after timings.
- **Exit:** named suites green; Puppeteer evidence attached; zero `src/server` imports reachable from pages.

### Phase 6: Electron integration (L): **DONE 2026-11-25** (plan below approved as written; exit criterion revised, see next paragraph)

**Exit criterion revised (user decision, 2026-11-25).** The original exit asked for create → stream → detach → reattach → settle "in headless Electron". The desktop app is single-window by design, unchanged from the original: a second launch only focuses the window, `window.open` is refused, and in desktop mode a plain browser tab is refused by the access policy. So two desktop windows cannot exist. The user chose to prove the lesson in **two browser windows** through the full stack (Phase 5 harness). The real Electron main stays covered for startup, supervision, capability, IPC, shutdown and upgrade by `naruprof-desktop-e2e.mjs`.

Delivered:
- `electron/launcher.cjs` (new): resolution, the drop-in env, spawn with IPC, the readiness gate (page AND capability-gated API), the bounded idempotent stop, and facade JSON reads.
- `electron/main.cjs`: launcher instead of the Next child; settings and themes through the facade before the window; an error dialog plus exit 1 on startup failure; quit, the last window and the updater all wait for the launcher to exit (10 s bound, then SIGKILL).
- `electron/appearance-chrome.cjs`: one shared resolution rule for the file reader and the facade reader.
- `electron-builder.yml`: a `naruprof` launcher slot (staged by Kong's assembly).
- Tests:
  - 188/188 Electron-related tests pass, after adapting those that asserted the old server child (server spawn arguments, the preference read from `settings.json`, the appearance read from files) to the launcher seam, with the same intent;
  - `naruprof-launcher.test.ts`: 10 unit tests;
  - the full renderer suite has no failures beyond the baseline's own.
- Desktop e2e (`scripts/naruprof-desktop-e2e.mjs`, evidence in `evidence/phase6/`): the real `main.cjs` under xvfb with a stub launcher. 17 checks, 5 consecutive green runs:
  - the drop-in seam and a per-launch capability; the binary path and IPC inheritance;
  - the window opens only after readiness; facade reads happen before the window;
  - the capability goes only on the window's `/api` requests; the IPC snapshot round trip works;
  - closing the last window gives a graceful SIGTERM, the app exits, no orphans;
  - a temp-profile relaunch keeps the data and auth locations and data, with a new capability;
  - a launcher crash produces a logged startup failure and no window.

Not covered locally (needs Kong's real launcher or a packaged build):
- a real `electron-builder` package and its update install (the updater ordering is unit-tested);
- the macOS and Windows runs.



Decisions taken with the user (2026-11-24); the cross-module shapes are parked in §5:
- **Launcher = drop-in for the old server child.** Electron allocates the loopback port and spawns the launcher with the *same* env the Next child got (`PORT`, `HOSTNAME=127.0.0.1`, `LH_DATA_DIR`, `LH_AUTH_FILE`, `LH_DESKTOP_SERVER=1`, per-launch `LH_DESKTOP_API_SECRET`) plus the Node IPC channel. Readiness = polling the public origin.
- **Sign-in IPC unchanged.** The ChatGPT and subscription lease channels attach to the launcher child with the message schemas byte for byte; the launcher relays to NARU's helper.
- **Settings through the facade.** Window chrome appearance and the auto-update toggle come from `GET /api/settings` + `/api/themes` with the desktop capability after readiness. Electron no longer reads NARU's data files.
- **Browser service.** The `--browser-service` mode is unchanged; Electron passes its binary path to the launcher as `NARUPROF_DESKTOP_BINARY`.

Proposed implementation (mechanical once approved):
1. `electron/launcher.cjs` (new): resolve the launcher command and spawn it (drop-in env + `NARUPROF_DESKTOP_BINARY`, `stdio: ignore/pipe/pipe/ipc`). Resolution: `NARUPROF_LAUNCHER` (an executable, or a `.js/.cjs/.mjs` file run with Electron-as-Node) for dev and tests; packaged default `Resources/naruprof/launcher` (`.cmd`/`.exe` on Windows), whose layout is Kong's manifest.
2. `electron/main.cjs`: replace the Next-server spawn with the launcher (one child, one supervisor). Readiness waits until `GET /` **and** `GET /api/settings` (with the capability) answer 200, i.e. renderer, Vert.x and NARU are up. Timeout 120 s.
3. **Readiness failure (error state):** log it, show `dialog.showErrorBox` with the log path, stop the launcher, exit 1. Today a startup failure leaves a windowless process running.
4. **Safe shutdown:** quit, the last window closing, and the updater all go through one idempotent `stopLauncher()`: SIGTERM, wait up to 10 s for its exit (the launcher stops its own children), then SIGKILL. The updater waits for the launcher to exit before `quitAndInstall` (today it only sends SIGTERM and races the swap).
5. Appearance: today's default palette until readiness, then the facade values before the window is created (so the first paint is right). `automaticUpdatesEnabled()` reads via the facade at each check; if unreadable, updates stay **on**, as today.
6. Dev mode (`LH_DEV_URL`): unchanged semantics, but it now points at a running **single origin** (Kong dev or the stand-in), not `next dev` directly (the renderer refuses `/api`).
7. `electron-builder.yml`: keep the renderer standalone resource; add a `naruprof/` launcher resource slot that Kong's manifest fills. Actual packaging needs Kong's artifacts and is verified at integration.
8. Tests:
   - adapt the source-text assertions (`automatic-updates`, `desktop-platform`, `browser-service-lifetime`, `desktop-dev-startup`) to the launcher;
   - new launcher unit tests (resolution, env, IPC attach, idempotent stop with timeout);
   - an Electron e2e under xvfb with a **stub launcher**: dynamic port per launch; readiness gate; capability header only on the owned origin; settings read through the facade before the window; ChatGPT IPC round trip to the launcher; last-window close stops the launcher with no orphans; a readiness-failure error state; and an **upgrade test with a temporary profile** (two launches, same data/auth locations and preserved data).

Original Phase 6 scope:
- `main.cjs`: start/supervise Kong's integrated launcher and use the single origin it supplies, instead of spawning Next.
  One supervisor per child; shutdown is safe from the updater or the last window closing.
- Keep: sender/window validation, capability injection, sandboxed preload, protected subscription IPC, attachment paths,
  native rendering helper, appearance bootstrap, release/update. Preserve the provider IPC message schemas.
- Web/dev mode (`LH_DEV_URL`) constraints and error states.
- Hand Kong: a runnable renderer, the desktop entry, a headless browser harness, readiness/dynamic-endpoint/packaged-asset/upgrade tests with temporary profiles.
  Until Kong exists, a minimal local proxy stands in for the single origin (test-only).
- **Exit:** create → stream → detach → reattach → settle passes in headless Electron against fixture peers.

### Phase 7: Integration of all modules (M, with the team)
- Swap in peer C (real NARU, twin, Kong). Same suites; golden diffs triaged together.
- Run the contract's integrated scenario (create, partial, detach/reattach, settle, reload, graph, practice, notes import,
  twin through Kong, Ditto stop/restart, crash recovery).
- Discuss the §5 items.
- Network: the modules run on separate team machines joined by **Tailscale** (team decision 2026-11-25, see §8 and
  `docs/tailscale-integration.md`). Only addresses change; no contract or code change.

## 4. Sequencing

```
Phase 1 ──► Phase 2 ──► Phase 3 ──► Phase 4 ──────────────┐
   └──► Phase 5 ──► Phase 6 ─────────────────────────────┴──► Phase 7 (integration)
```
Critical path: **1 → 5 → 6 → 7**. The renderer and Electron work is the longest, and the brief says it keeps the milestone open.

## 5. Parked for the integration discussion (no action before then)

| Topic | Current behaviour (as contract-silent default) |
|---|---|
| ~~Should NARU re-run the browser/desktop checks, or trust the Vert.x bearer?~~ **Settled (INTEGRATION-VERTX.md, 2026-11-25):** NARU authenticates Vert.x and does **not** repeat the browser checks; Vert.x is the only enforcement point. | Vert.x enforces the global policy and still carries the original public context (Host, Origin, Sec-Fetch-Site, `x-learnharness-*`, trusted `X-Forwarded-Proto`). |
| Desktop launcher interface | Electron spawns Kong's launcher as a drop-in for the old server child (same env names + Node IPC), readiness by polling the origin; adds `NARUPROF_DESKTOP_BINARY`; packaged path `Resources/naruprof/launcher`. Kong to confirm or adjust. |
| macOS renderer title guard | When the launcher runs the renderer on Electron's Node (macOS), it must preload `server-title-guard.cjs` (shipped in Resources), as Electron did for the old server child. |
| Launcher payload staging | Kong's assembly fills `learnharness/naruprof-launcher/` before `electron-builder`. |
| Sign-in IPC relay | The launcher relays the unchanged `lh:chatgpt` / subscription IPC messages to NARU's compatibility helper. |
| Next.js advisory | The pinned baseline Next 16.4.3 triggers a known-vulnerability notice at build time. The reference peer stays pinned (fidelity); upgrading the shipped renderer is a team decision for Phase 5/7. |
| Does NARU also enforce upload limits? | Vert.x enforces them as the assignment requires; NARU's 413 bodies pass through when it answers first. |
| Renderer SSR allow-list scope | `GET /api/settings`, `/api/themes`, `/api/chats/{id}`. |
| Error body for an unreachable NARU | `503 {"error":…,"code":"naru_unavailable"}`. |
| Correlation header | `X-Request-Id`: validated or generated, forwarded to NARU and echoed. |
| Who owns the Java client for NARU? | In the Pyramid, a module publishes its own remote client (`service-rest-cli`). The contract publishes NARU only as an HTTP route inventory, so Vert.x carries its own `NaruHttpClient`. NARU could publish it at integration. |
| Split this module into Maven sub-projects? | Layering is enforced by 8 ArchUnit rules at test time; the whitepaper prefers compile-time isolation through sub-projects (`contract`, `service`, `adapter`, `client`, `assembly`). Changes the build layout other teams see, so it is a team decision. |
| NARU feature blockers (handoff Appendix B) | NARU implements 45 of 69 method/path pairs. Vert.x relays the missing 24 and preserves NARU's refusal (`BlockedNaruRoutesTest`); the features are NARU's to build, never synthesized in Vert.x. |
| Renderer tolerance of NARU's missing routes (user decision, 2026-11-25) | During the team run, `GET /api/graph/costs` answered 404 and the home page crashed ("This page couldn't load"): the original readers stored any JSON as data. Three readers now accept only a successful answer and otherwise keep their original fallback (cost pill hidden or kept, search unavailable): `minimal-home.tsx`, `graph-view.tsx`, `settings/agent-section.tsx`. No answer is synthesized anywhere; Vert.x still relays NARU's refusal unchanged, and the features return as soon as NARU implements the routes. |
| ~~Tailscale: machine names, tailnet, policy owner~~ **Settled (handoff):** NARU on Linux (also the test runner), Vert.x+renderer on Ubuntu 24.04 (`vertx-box`), Kong on Windows, twin/Ditto on a second Windows computer; tags `tag:naruprof-{naru,vertx,kong,ditto,test-runner}`; `grants` policy in handoff Appendix C, applied once by one administrator. | Real identities, IPs, profile UUID and tokens come on the day of the run. |
| ~~Tailscale: who may browse~~ **Settled (handoff):** testers reach only Kong `:8080`; the NARU test runner temporarily reaches every boundary. | `LH_ALLOWED_HOSTS` = the Kong names testers use; IP literals pass. |
| ~~Public origin over the tailnet~~ **Settled (handoff):** plain `http://<KONG_TS_IP>:8080`; no Funnel, Serve, exit node or subnet routing. | |
| ~~Separate management port for NARU / twin health~~ **Settled (handoff):** health stays on the service ports (8082, 8083) for Kong's probes; the renderer is probed at `/`. | Bearer tokens still block application use from Kong's computer. |
| Fixture token sharing across machines | One set per session (`openssl rand -hex 32`), shared through an end-to-end encrypted channel, each machine gets only its own, rotated after each session. |
| ~~Kong launcher "remote peers" mode~~ **Settled (handoff):** in the team run each owner starts their own service; ours via `scripts/naruprof-team-run.sh start`. | |

## 6. Working agreement
- Small commits per phase step, with tests in the same commit as the behaviour.
- STATUS.md is updated at each phase exit. REVIEW.md stays the historical record.

## 7. Pre-integration audit (2026-11-25)

The finished work was checked against the Pyramid whitepaper, the PetStore example, the assignment and the integration contract.

**Pyramid mapping (verified on the import graph and by ArchUnit):** web adapter (`adapter`) → published facade (`contract/facade/PublicApplicationFacade` + DTOs) → service implementation (`service`) → peer contracts (`NaruFacade`, `TwinSummaryFacade`, the DAL API role) → remote clients (`client`, the `dal-http` / rest-client role, as PetStore's `PetCatalogModuleRestCli`) → assembly (`assembly`). No layer skipping; NARU is a hard dependency and the twin an optional one that degrades gracefully; Vert.x owns no data.

**Fixed in this audit:**
1. **Renderer calls carry no browser context.** Contract: "Vert.x reconstructs the public browser context only for the trusted Kong caller." Renderer (SSR) calls used to drop only `X-Forwarded-Proto`; they now also drop `Origin`, `Sec-Fetch-*` and `x-learnharness-*`. Test: `browserContextIsReconstructedOnlyForTheGateway`, mutation-checked.
2. **Wiring only in the assembly.** Adapter, service and clients are plain classes. The assembly builds every bean and owns the listener's lifecycle. 3 new ArchUnit rules (8 in all), mutation-checked.
3. **The two-window milestone, rendered** (Phase 5 above; Phase 6 exit revised by user decision).
4. Stale lines in this plan and in STATUS.md corrected.

**Known, deliberate differences from the whitepaper:**
- The public facade is transport-shaped (`forward(FacadeRequest)`), not a typed business facade. Vert.x is a relay and NARU makes every application decision (contract), so the typed, agent-discoverable facade belongs to NARU.
- Narrower resilience than the assignment allows: retry only when no connection could be made; the NARU breaker counts transport failures only; per-route header deadline (user choice).
- Sub-projects and NARU client ownership: parked in §5.

## 8. Integration network: Tailscale (confirmed handoff, 2026-11-25)

**Authority: `docs/INTEGRATION-VERTX.md`**, the final handoff confirmed with the team. Where it differs from earlier plan text, it wins. Explanatory guide: `docs/tailscale-integration.md`.

- **Topology:** NARU (Linux, also the test runner) · Vert.x + renderer (Ubuntu 24.04, ours) · Kong (Windows) · twin/Ditto (Windows), one tailnet, addressed by Tailscale IPv4.
- **Role of Tailscale:** private, encrypted reachability and network least privilege (`grants` matching the call graph). Not service authentication (role bearer tokens stay on every hop), not the public origin (Kong), not part of the product.
- **Vert.x settings:** `VERTX_HOST=$(tailscale ip -4)`, port 8081; `NARU_HTTP_URL=http://<NARU_TS_IP>:8082`; `TWIN_URL=http://<DITTO_TS_IP>:8083`; renderer on `<VERTX_TS_IP>:3000` with `VERTX_URL=http://<VERTX_TS_IP>:8081`; `LH_DESKTOP_SERVER=false`; `LH_ALLOWED_HOSTS` = Kong names. `scripts/naruprof-team-run.sh start|check` applies and probes them.
- **Code changes the handoff required (2026-11-25):**
  - twin retry only when no connection was made;
  - twin 200 passed through with its own bytes and content type, after validation;
  - `BlockedNaruRoutesTest` for the 24 NARU gaps;
  - `npm run start:integrated` for the renderer's bind address.

  Everything else in the handoff was already implemented and tested (see the PR).

**First team run (2026-11-25).** `scripts/naruprof-team-run.sh check` passed 16/16 with the real
NARU, twin and Kong. Learning works end to end through Kong (`POST /api/chat` → `{"ok":true}`,
stream attached, twin read through Kong). Findings:

| Finding | Owner | Status |
|---|---|---|
| Home page crashed on NARU's 404 for `GET /api/graph/costs` | Vert.x team (renderer) | Fixed: the readers tolerate refused routes (§5). |
| Sending stuck on "Thinking…" (`crypto.randomUUID` unavailable on plain-HTTP origin) | Kong + team | Workaround: browser secure-origin setting (tailscale-integration.md §6.4). Lasting fix: Kong HTTPS, a team decision. |
| Empty answers and quiz options shown as "Option A/B/C/D" (model swaps `label`/`value`) | NARU | Context window of 4096 tokens is too small for the teaching prompt; raise `num_ctx` or use a stronger model. Renderer correctly shows `label`. |
| Intermittent 503 / React #441 while NARU restarts | NARU | Keep NARU running during tests. |
| Slow loads (all paths relayed through DERP) | all owners | Allow direct Tailscale UDP (Windows Firewall) or share a network. |
| 24 NARU method/path pairs still missing | NARU | Tracked in §5. |
