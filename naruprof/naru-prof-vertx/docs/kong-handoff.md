# Vert.x facade: handoff to the Kong team

What the Kong module needs from `naru-prof-vertx`, based on what this module implements and has
tested (2026-11-25). Everything here follows `integration-v1.md`; points the contract leaves open
are listed in `PLAN.md` §5 and will be settled at integration. Measurements come from
`StreamingResilienceTest` (loopback, one machine; `evidence/phase3/timings.json`).

## 1. Running the facade

| | |
|---|---|
| Standalone (dev placeholders) | `mvn spring-boot:run -Dspring-boot.run.profiles=dev` |
| Integrated | `mvn spring-boot:run` (or the jar) with the environment below; startup fails closed if any credential or the profile id is missing |
| Listener | `VERTX_HOST` (default `127.0.0.1`) : `VERTX_PORT` (default `8081`; `0` = ephemeral) |
| Readiness | `GET /internal/health/ready` → 200 `{"status":"ready"}` once the listener and route table are installed; 503 before |
| Liveness | `GET /internal/health/live` → 200 |

`/internal/**` is a private management surface. Do not route it from the public listener.

**Team run:** the confirmed configuration is `docs/INTEGRATION-VERTX.md` (Vert.x and renderer on
`<VERTX_TS_IP>:8081` and `:3000`; Kong probes the renderer at `/`). The explanatory guide is
`docs/tailscale-integration.md`. Where this document and the handoff differ, the handoff wins.

Environment (contract names): `NARU_HTTP_URL`, `TWIN_URL`, `NARUPROF_PROFILE_ID`,
`GATEWAY_TO_VERTX_TOKEN`, `RENDERER_TO_VERTX_TOKEN`, `VERTX_TO_NARU_TOKEN`, `VERTX_TO_TWIN_TOKEN`,
plus the original public-policy inputs `LH_DESKTOP_API_SECRET`, `LH_DESKTOP_SERVER`,
`LH_ALLOWED_HOSTS` (same meaning as in LearnHarness).

## 2. What Vert.x expects on each request from Kong

- `Authorization: Bearer <GATEWAY_TO_VERTX_TOKEN>`. Without a valid service bearer, every `/api` call gets 401. Remove the caller's own `Authorization` before setting it.
- **Original `Host`** preserved, and a Kong-generated **`X-Forwarded-Proto`**. Vert.x applies the original browser Host / cross-site check, and NARU's ported handlers compare `Origin` with the addressed Host and scheme (custom provider, subscriptions, Claude Code).
- `Origin`, `Sec-Fetch-Site` and the `x-learnharness-*` request markers passed through unchanged. That includes the desktop window capability `x-learnharness-desktop`, which Vert.x validates.
- `X-Request-Id`: optional. If it matches `[A-Za-z0-9._-]{1,64}` Vert.x uses it as the correlation id, otherwise it generates one. It is echoed on the response and forwarded to NARU.
- Both `/api` and `/api/...` go to Vert.x with the raw path and query unchanged. Vert.x forwards the query **byte for byte**, including malformed escapes, which NARU decides on.

## 3. Streaming routes (no buffering)

These answers are long-lived or incremental. Kong must not buffer them, must not transform them in ways that delay delivery, and must not retry them:

| Route | Form | Notes |
|---|---|---|
| `GET /api/events` | SSE, named events | Long-lived. The source sends `: ping` every **25 s** when idle and flushes headers only with its first frame, so the first byte can take up to 25 s. |
| `GET /api/chats/{id}/stream` | SSE | Replays the active turn, then live frames; ends with `data: [DONE]`. An idle chat returns the settled sentinel at once. |
| `POST /api/chat` | JSON, or SSE (pending-sibling branch) | |
| `POST /api/chats/{id}/side-chats`, `GET …/side-chats/{threadId}` | **NDJSON** (`application/x-ndjson`) | A side answer keeps running when its view closes. |
| `/api/plugins/{id}/documents/markdown` | streamed upload | Request buffering must be off. |

Facts measured through Vert.x (one machine, loopback):
- **Time to frame:** p50 ≈ 3 ms, p95 ≈ 2.6–4.3 ms, first frame ≈ 4.6 ms, with a producer writing every 50 ms. Frames are flushed as they arrive, never batched.
- **Backpressure:** when the client stops reading, the upstream stops writing. About 8–9 MiB sits in flight (socket buffers plus a bounded 8-chunk queue), out of a 256 MiB stream. The drain runs at about 530 MiB/s.
- **Isolation:** with 4 stalled streams open, admission p95 ≈ 1.2 ms (vs ≈ 1.7 ms with none).
- Vert.x has **no idle timeout on public streams**. A quiet lesson is limited only by the caller and NARU.

Recommendations for Kong (its decision):
- upstream read timeouts on streaming routes well above 25 s, and long enough for a quiet turn;
- zero retries for mutations and for any stream after the first byte.

## 4. Status codes and failure behaviour Kong will see from Vert.x

- **NARU unreachable before headers:** `503 {"error":"The learning service is unavailable.","code":"naru_unavailable"}`. Other NARU failures before headers: `502 {"code":"naru_bad_gateway"}`.
- **NARU failure after headers:** the connection is **reset**, not ended cleanly, so the renderer's bounded recovery runs. Do not convert this into a synthetic successful end.
- **Public-boundary refusals:** 401 (no service bearer), and 403 with the original LearnHarness messages (desktop capability, host not allowed, cross-site write).
- **Upload limits (the source's five):**
  - `/api/graph/import`: 26 MiB
  - `/api/plugins/{id}/documents/markdown`: 26 MiB
  - `/api/subscriptions`: 16 KiB
  - `/api/custom-provider`: 64 KiB
  - `/api/graph/sources`: 64 KiB (answered 400)

  Bodies at exactly the limit pass; the source answers anything larger. Kong's body limits must **admit** 26 MiB plus multipart overhead.
- **An answer that starts before the request body was fully read** (early refusal or oversize) carries `Connection: close`; Vert.x then drains the rest of the body for up to 5 s and closes.
- **NARU circuit breaker:** after 5 consecutive *transport* failures (no response at all), Vert.x answers `503 naru_unavailable` immediately for 5 s, then lets one probe through. HTTP answers from NARU (any status) and failures after headers never trip it.
- **Retry:** only GET/HEAD, only once, and only when no connection to NARU could be made. Kong should not add its own retries on top for mutations or streams.
- **Header deadline:** quick routes get `503 naru_unavailable` if NARU sends no response headers within **30 s**. Streams and long routes have no deadline: events, chat stream, chat admission, side chats, steer, import, documents, plugin call, custom-provider, coverage extract.
- **Shutdown:** readiness turns 503 at once. New `/api` requests get `503 {"code":"facade_shutting_down"}` with `Connection: close`. In-flight finite requests may finish for up to 10 s; open streams are then reset (clients reconnect).
- **Twin summary** `GET /api/naruprof/twin/summary`: 200 with the contract body, `404 {"code":"twin_missing"}`, `503 {"code":"twin_unavailable"}`. A Ditto outage never affects learning routes.

## 5. Desktop: how Electron starts the launcher

Electron (in `learnharness/electron`) starts Kong's integrated launcher as a **drop-in for the old Next server child** (parked in PLAN.md §5 for Kong to confirm):

- **Command:** `NARUPROF_LAUNCHER` (dev/tests; a `.js/.cjs/.mjs` file runs on Electron's Node), else the packaged `Resources/naruprof/launcher` (`launcher.exe`, then `launcher.cmd`, on Windows). Kong's assembly stages it into `learnharness/naruprof-launcher/` before `electron-builder`.
- **Environment:**
  - `PORT` (Electron picks a free loopback port; serve the public origin there) and `HOSTNAME=127.0.0.1`;
  - `LH_DATA_DIR` and `LH_AUTH_FILE` (userData; keep them across upgrades);
  - `LH_DESKTOP_SERVER=1` and a fresh per-launch `LH_DESKTOP_API_SECRET` (give it to Vert.x as-is);
  - `NARUPROF_DESKTOP_BINARY`, Electron's binary, which NARU uses to start `--browser-service`.
- **stdio:** `ignore, pipe, pipe, ipc`. The IPC channel carries the unchanged ChatGPT and subscription lease messages (`lh:chatgpt`, `lh:subscriptions`) for the launcher to relay to NARU's compatibility helper.
- **Readiness:** Electron polls `GET /` and `GET /api/settings` (with the desktop capability) on the origin until both are 200, for up to 120 s. If the launcher exits first, Electron shows an error and exits 1.
- **Shutdown:** SIGTERM to the launcher, then SIGKILL after 10 s. The launcher stops its own services. The updater waits for the launcher to exit before installing.
- **macOS:** when the launcher runs the renderer on Electron's Node, it should preload `Resources/server-title-guard.cjs`, as Electron used to.

The stub launcher `learnharness/scripts/naruprof-stub-launcher.cjs` is a working reference for this interface. `scripts/naruprof-desktop-e2e.mjs` runs the real Electron against it.

## 6. Reusable test assets

- `ScriptedNaruPeer` (Java): a deterministic NARU stand-in, including flood, drip and error-then-settle streams.
- The reference-peer suite (`mvn -Preference test`): the original LearnHarness behind Vert.x, compared answer by answer; golden transcripts in `src/test/resources/golden/`.
- `learnharness/scripts/naruprof-renderer-evidence.mjs`: the browser, a single-origin stand-in, Vert.x and the NARU stand-in end to end. Its single-origin stand-in shows the routing Kong takes over.
