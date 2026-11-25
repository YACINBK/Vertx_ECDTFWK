# NaruProf Vert.x Module Status

## 1. Purpose

This module implements the Java/Spring Boot/Vert.x compatibility facade for the NaruProf project. Its responsibility is to keep the public LearnHarness HTTP and SSE behavior on the edge while forwarding application decisions to NARU and profile projections to the Twin/Ditto side.

The ownership boundary is deliberate:

- **Vert.x owns the public HTTP/SSE transport facade.**
- **NARU owns chat admission, turn execution, persistence, replay, settlement, and abort decisions.**
- **Twin/Ditto owns projected profile summaries.**
- **Kong owns public origin, proxying, launcher, supervision, and integrated packaging.**
- **Vert.x must not become a second NARU backend.**

The current implementation is a working transport milestone. The two-window disconnect/reattach milestone is proven end to end through the real Vert.x stack against a scripted NARU peer (`FacadeEndToEndTest`). It also has a static two-browser demonstration. It is not yet the complete production integration or the final renderer/Electron implementation.

> **Review 2026-11-23:** see [REVIEW.md](REVIEW.md) for the defects found in the first milestone, the fixes, and the ordered open work. This file was updated to match.

## 2. Architecture

### Framework-independent contracts

The business-facing contracts are framework-independent and contain only module-owned types:

- `FacadeRequest`
- `FacadeResponse`
- `RequestBody`
- `ResponseBody`
- `Header`
- `QueryParameter`
- `PeerFailure`
- `NaruFacade`
- `TwinSummaryFacade`
- `PublicApplicationFacade`

Vert.x types and Spring types do not leak into these contracts. ArchUnit tests protect this boundary.

### Public orchestration

`PublicApplicationFacade` separates public application operations from private peer transports:

- Ordinary application requests are forwarded to `NaruFacade.exchange(...)`.
- Profile summary reads are delegated to `TwinSummaryFacade.summary()`.
- The default implementation is intentionally thin.

`DefaultPublicApplicationFacade` does not create or track turns, execute agents, persist turns, or decide canonical outcomes.

### Public HTTP adapter

`VertxHttpServer` owns the lifecycle-managed public listener and route table:

- Live/ready health endpoints (private management surface, unauthenticated).
- Authentication and the original public-boundary policy for every `/api` request (`PublicAccessPolicy`).
- Twin profile summary route (the only Vert.x-owned `/api` route).
- General `/api` forwarding. No route-level validation: NARU owns admission, validation and method refusal.
- Access log per request (correlation id, route template, status, duration).
- Static `/demo` milestone page, only when `naruprof.vertx.demo-enabled=true` (dev profile).

`PublicRequestTranslator` converts Vert.x incoming requests into framework-independent facade requests. It preserves:

- HTTP method.
- Escaped path.
- Ordered duplicate query values.
- Duplicate headers.
- Finite streaming request bodies.

`PublicResponseWriter` converts facade responses back into Vert.x responses and streams bodies with downstream cancellation support.

### Private peer transports

`NaruHttpClient` forwards the complete HTTP contract to the private NARU origin. It preserves method, path, query values, request headers, streaming request bodies, response status, response headers, SSE content, and streamed response bodies.

`TwinHttpClient` reads the private twin summary endpoint and exposes the six required profile fields as decimal or opaque strings according to the contract. Profile identity is sourced only from trusted configuration.

Credentials are kept in separate configuration values and are never placed in public URLs, SSE, fixtures, logs, or responses.

## 3. Implemented behavior

### Public routes

The following public behavior has been implemented:

- Health live and ready endpoints.
- Gateway/renderer bearer authentication, desktop capability and browser Host/cross-site checks.
- Transparent `/api` forwarding with private-hop header hygiene and the `VERTX_TO_NARU_TOKEN` bearer.
- Twin profile summary with deadline, single safe retry and circuit breaker.
- `POST /api/chat` admission and `GET /api/chats/:id/stream` reattachment, as plain forwards.
- Static `/demo` milestone page (dev profile only).

The chat admission route forwards the JSON body unchanged. It does not parse teaching input or create a second turn registry.

The reattachment route forwards the request to NARU. Replay, active state, live subscriber events, `turn-settled`, and `[DONE]` remain NARU-owned.

### Streaming request bridge

The public request body is paused during translation. Its handlers are installed synchronously on the originating Vert.x context, while Java `Flow` demand is mapped to Vert.x `fetch(amount)`.

The bridge retains:

- Early completion.
- Early failure.
- Pending downstream demand.
- Cancellation.
- Originating-context scheduling.

This prevents a finite public POST from losing completion while preserving backpressure.

### Streaming response bridge

The public writer pipes with `endOnFailure(false)`. An upstream failure after headers **resets** the public connection, so the renderer runs recovery instead of seeing a clean end. A caller that leaves before NARU headers cancels the pending exchange, which resets the private request.

The NARU response bridge uses bounded buffering:

- Maximum buffered chunk count: eight.
- The upstream response resumes below the high-water mark.
- The upstream response pauses at or above the high-water mark.
- Java `Flow` demand controls downstream delivery.
- Downstream cancellation resets the upstream response.
- Partial and final SSE data remain distinct.

The implementation deliberately avoids an unrestricted `resume()` policy.

### Reattachment semantics

`FacadeEndToEndTest.twoWindowsDisconnectReattachAndEachShowExactlyOneSettledAnswer` runs the real public server, facade and NARU client against `ScriptedNaruPeer`:

1. Windows A and B attach to the same turn and both see the partial.
2. A disconnects. NARU sees that subscriber released, the turn keeps running, and there are zero aborts.
3. A reattaches and receives the compact replay.
4. After settlement, A and B each show exactly one `turn-settled`, one answer and one `[DONE]`.
5. An idle reattach returns only the settled sentinel.

The real HTTP fixtures also cover:

- Finite public POST forwarding.
- Partial SSE delivery before peer settlement.
- Final SSE completion.
- Disconnect followed by reattachment on the public route.

## 4. Static two-browser demo

The static milestone demo is served at:

```text
http://127.0.0.1:8081/demo
```

It is deliberately independent of Ollama, LearnHarness NARU, provider credentials, model configuration, and real inference.

### Browser A

Browser A:

1. Starts a mocked turn.
2. Shows two concrete mock partial answers.
3. Displays the generated Browser B URL.
4. Provides a disconnect action.

### Browser B

Browser B:

1. Opens the generated URL.
2. Replays the mocked partial state.
3. Receives one settled answer.
4. Receives `[DONE]`.

The demo is explicitly labeled as static fixture data. It demonstrates the user-visible milestone and two-browser workflow without pretending that static text came from a real model.

## 5. Validation

The module is a standalone Maven project using:

- Java Temurin 25.
- Maven 3.9.11.
- Spring Boot 3.5.7.
- Vert.x 4.5.10.
- ArchUnit 1.4.1.

Run the complete suite:

```bash
cd /mnt/data/Vertx_ECDTFWK/Vertx_ECDTFWK/naruprof/naru-prof-vertx

export JAVA_HOME=/home/yacin/.local/opt/jdk-25
export PATH="$JAVA_HOME/bin:/home/yacin/.local/opt/apache-maven-3.9.11/bin:$PATH"

timeout 300s mvn -q clean test
```

Latest validation (2026-11-23 review, run 5× consecutively):

```text
54 tests
0 failures
0 errors
```

## 5a. Reference-peer suite (Phase 1)

The original LearnHarness (pinned baseline) runs as a peer behind Vert.x. Answers are compared with the baseline called directly, and with golden transcripts.

```bash
scripts/reference-peer.sh                     # once: builds .reference/learnharness (gitignored)
mvn -Preference test -Dreference.node=/home/yacin/.nvm/versions/node/v26.13.1/bin/node
mvn -Preference test -Dgolden.update=true ... # only when the baseline intentionally changes
```

Latest (2026-11-24): 14 reference tests, 5 consecutive green runs; Phase 2 complete:
- core scenario, live turn, two-window milestone on the real baseline, window events;
- 110-call inventory sweep;
- stream routes;
- upload limits (all five source limits) at the exact limit and limit+1;
- binary/assets, byte-identical;
- settings and configuration (44 steps);
- graph, activity and plugins (31 steps).

Default `mvn test`: 61 tests, 5 consecutive green runs. Golden files: `src/test/resources/golden/` (8), with ids, times, ports, peer paths and build-specific digests masked.

Upload bounds: see PLAN.md Phase 2 group 2 (`UploadLimits`, `upload-refusal-grace`, `naru-keep-alive-timeout`).

## 5a-bis. Streaming under pressure (Phase 3)

`StreamingResilienceTest` (default suite): backpressure, mid-stream release, frame latency, error ordering, reattach races, isolation. Timings in `evidence/phase3/timings.json`; the handoff for Kong is in `docs/kong-handoff.md`.

## 5a-ter. Resilience and operations (Phase 4)

NARU breaker and safe-read retry, per-route header deadline, graceful shutdown, Logback with redaction. See PLAN.md Phase 4 and `docs/kong-handoff.md` §4. Settings: `naruprof.vertx.peers.*` in `application.yml`.

## 5b. Renderer (Phase 5)

The renderer (`learnharness/`) reads only through the Vert.x facade; see PLAN.md Phase 5. End-to-end evidence (32 checks, screenshots 1–13):
- first paint, the first frame before completion, settle, reload;
- the plugin question: pending → reload → submit in its editor → tests pass → reload;
- code block and KaTeX rendering;
- **the assignment's milestone in two rendered windows:** both see the lesson mid-stream, A disconnects, B keeps receiving, A reconnects and catches up, both settle with exactly one copy of every part (also after reload).

The desktop app is single-window by design (as in the original), so the two-window lesson runs in two browser windows (user decision, 2026-11-25).

```bash
cd learnharness && npm run build    # once (plugins:setup first on a fresh checkout)
JAVA_HOME=… MAVEN_BIN=…/mvn xvfb-run -a node scripts/naruprof-renderer-evidence.mjs   # → ../evidence/phase5
```

## 5c. Desktop (Phase 6)

Electron starts and supervises the integrated launcher as a drop-in for the old server child; see PLAN.md Phase 6 and `learnharness/electron/launcher.cjs`. Evidence:

```bash
cd learnharness && xvfb-run -a node scripts/naruprof-desktop-e2e.mjs   # → ../evidence/phase6
NARUPROF_LAUNCHER=/path/to/launcher electron .                          # run against a real launcher
```

## 5d. Running the real frontend

**Locally, with stand-ins** (before the other modules are reachable): the real renderer and Vert.x,
the original LearnHarness backend standing in for NARU, and a small proxy standing in for Kong:

```bash
cd learnharness
MAVEN_BIN=$(which mvn) node scripts/naruprof-live.mjs --fixture-model   # → http://127.0.0.1:8080/
```

`--fixture-model` streams a scripted reply, so no API key is needed. Without it, connect a provider
in Settings. Data is kept in `.live/`. Ctrl+C stops everything.

**Team run over Tailscale** (the confirmed configuration, `docs/INTEGRATION-VERTX.md`; how-to in
`docs/tailscale-integration.md` §5):

```bash
scripts/naruprof-team-run.sh start   # Vert.x (integrated profile) + renderer on $(tailscale ip -4):8081 / :3000
scripts/naruprof-team-run.sh check   # the handoff's probes: health, settings agreement, refusals, twin, Kong
```

The settings come from `~/.config/naruprof/team.env` (`chmod 600`, never committed). The
renderer's own launch is `npm run start:integrated` (`HOSTNAME`, `PORT`, `VERTX_URL`,
`RENDERER_TO_VERTX_TOKEN`).

## 6. Launching the static demo

Only the Vert.x module is needed for the static demo. The base configuration fails closed without credentials, so local runs use the `dev` profile (placeholder credentials, demo enabled):

```bash
cd /mnt/data/Vertx_ECDTFWK/Vertx_ECDTFWK/naruprof/naru-prof-vertx

export JAVA_HOME=/home/yacin/.local/opt/jdk-25
export PATH="$JAVA_HOME/bin:/home/yacin/.local/opt/apache-maven-3.9.11/bin:$PATH"

mvn spring-boot:run -Dspring-boot.run.profiles=dev
```

Wait until the startup log contains:

```text
Started VertxFacadeApplication
```

Open one browser:

```text
http://127.0.0.1:8081/demo
```

Then:

1. Click `Browser A — Start mocked turn`.
2. Observe two partial fixture answers.
3. Click `Browser A — Disconnect`.
4. Copy the generated Browser B URL.
5. Open it in a separate browser.
6. Click `Browser B — Attach`.
7. Verify replay, one settled answer, and `[DONE]`.

## 7. Live-peer launch

The static demo does not require the source peers. A live NARU/LearnHarness peer can be started independently for real transport tests.

### NARU/LearnHarness source peer

```bash
cd /mnt/data/Vertx_ECDTFWK/Vertx_ECDTFWK/naruprof/naru-prof-vertx/learnharness

export PATH=/home/yacin/.nvm/versions/node/v26.13.1/bin:$PATH

npm ci
npx next dev -H 127.0.0.1 -p 8082
```

This service is optional for the static demo.

### Vert.x peer

```bash
cd /mnt/data/Vertx_ECDTFWK/Vertx_ECDTFWK/naruprof/naru-prof-vertx

export JAVA_HOME=/home/yacin/.local/opt/jdk-25
export PATH="$JAVA_HOME/bin:/home/yacin/.local/opt/apache-maven-3.9.11/bin:$PATH"

mvn spring-boot:run -Dspring-boot.run.profiles=dev
```

### Live verification

```bash
curl http://127.0.0.1:8081/internal/health/live
curl http://127.0.0.1:8081/internal/health/ready
# every /api call needs the gateway (or renderer) bearer; dev placeholder shown
curl -H "Authorization: Bearer dev-gateway-to-vertx" "http://127.0.0.1:8081/api/jobs?chatId=test"
```

The Next.js source peer is the *original* LearnHarness, not the NARU port. It does not understand the Vert.x bearer, and in browser-only mode it applies its own Host check to the Host that Vert.x sets.

A live turn also requires LearnHarness to have a valid strong model/provider configuration. That configuration is outside the demo and must not be represented as a Vert.x responsibility.

## 8. Current boundaries

Complete in the current implementation:

- Gateway/renderer authentication and the ported desktop/browser policy.
- Private-hop header hygiene and the NARU service credential.
- Per-peer connection pools, twin deadline, retry and circuit breaker.
- Mid-stream failure reset; early-disconnect release.
- Access logging with route templates.
- End-to-end two-window milestone test against a scripted NARU peer.

- Framework-independent contracts.
- Spring and Vert.x composition root.
- Typed configuration.
- Public request/response adapter.
- Real NARU HTTP client.
- Real twin HTTP client.
- Chat admission forwarding.
- Stream reattachment forwarding.
- Bounded response buffering.
- Finite public request completion.
- Real HTTP partial-SSE and reattachment fixtures.
- Static two-browser milestone demo.

Not yet complete:

- Route-inventory contract suite (one scripted test per route; `/api/activity/abort` is forwarded and covered by the E2E test).
- Streaming per-route upload limits (25 MB import, 26/25/2 MiB documents, 16 KiB subscriptions, 64 KiB custom provider).
- Slow-socket, heartbeat and reattach-race tests.
- NARU breaker/deadline for finite (non-stream) calls; Logback configuration.
- Twin/Ditto real integrated deployment.
- Kong launcher and public-origin assembly.
- Working adapted renderer.
- Electron integration.
- Production browser/Electron acceptance suite.
- Live-provider end-to-end user answer generation.

## 9. Guardrails respected

The implementation follows these constraints:

- Vert.x does not own turn state or canonical turn settlement.
- Vert.x does not execute agents or persist learning data.
- Public profile identity does not come from request parameters.
- Internal peer credentials remain private: caller credentials, the desktop capability, `Host`, cookies and forwarding headers are stripped. NARU receives only `VERTX_TO_NARU_TOKEN`.
- The listener binds only the configured host (previously `listen(port)` bound 0.0.0.0).
- Vert.x makes no application decisions (the earlier `/api/jobs` validation was removed).
- Request and response bodies use backpressure-aware streams.
- No unrestricted response-stream resume policy was retained.
- NARU remains the source of replay and settlement.
- The static demo is visibly fixture-only.
- Temporary integration attempts that were flaky or inconclusive were removed.
- Full suite validation is retained.

## 10. Repository locations

Primary implementation:

- [VertxHttpServer.java](src/main/java/org/naruprof/vertx/adapter/VertxHttpServer.java)
- [PublicRequestTranslator.java](src/main/java/org/naruprof/vertx/adapter/PublicRequestTranslator.java)
- [PublicResponseWriter.java](src/main/java/org/naruprof/vertx/adapter/PublicResponseWriter.java)
- [NaruHttpClient.java](src/main/java/org/naruprof/vertx/client/NaruHttpClient.java)
- [TwinHttpClient.java](src/main/java/org/naruprof/vertx/client/TwinHttpClient.java)
- [PublicAccessPolicy.java](src/main/java/org/naruprof/vertx/adapter/PublicAccessPolicy.java)
- [PeerHeaders.java](src/main/java/org/naruprof/vertx/client/PeerHeaders.java)
- [DefaultPublicApplicationFacade.java](src/main/java/org/naruprof/vertx/service/DefaultPublicApplicationFacade.java)
- [index.html](src/main/resources/demo/index.html)

Verification:

- [VertxHttpServerTest.java](src/test/java/org/naruprof/vertx/adapter/VertxHttpServerTest.java)
- [NaruHttpClientTest.java](src/test/java/org/naruprof/vertx/client/NaruHttpClientTest.java)
- [FacadeEndToEndTest.java](src/test/java/org/naruprof/vertx/FacadeEndToEndTest.java)
- [PublicAccessPolicyTest.java](src/test/java/org/naruprof/vertx/adapter/PublicAccessPolicyTest.java)
- [ScriptedNaruPeer.java](src/test/java/org/naruprof/vertx/fixture/ScriptedNaruPeer.java)
- [ContractBoundaryTest.java](src/test/java/org/naruprof/vertx/architecture/ContractBoundaryTest.java)

Authority documents:

- [Vert.x assignment](implementation-prompts/02-naru-prof-vertx.md)
- [Integration contract](implementation-prompts/contracts/integration-v1.md)
- [LearnHarness route inventory](implementation-prompts/contracts/learnharness-routes.md)

## 11. Code-reading guide

Use this section when asked to explain a part of the implementation. Start with the ownership rule, then describe the exact method path and state transitions.

### Spring startup

`assembly/VertxRuntimeConfiguration` is the composition root (the Pyramid assembly layer). Since the pre-integration audit (2026-11-25) it is the **only** place where concrete classes are chosen and wired; the web adapter, the application service and the peer clients are plain classes with no Spring types:

1. `@EnableConfigurationProperties(VertxProperties.class)` binds environment variables and `application.yml` values into a typed configuration record.
2. `VertxRuntimeConfiguration` creates the Vert.x instance, the NARU and twin clients (each with its own pool), `DefaultPublicApplicationFacade`, and `VertxHttpServer` (with its request translator and response writer).
3. It also registers a `SmartLifecycle` bean that calls `VertxHttpServer.start()` once the context is ready and `stop()` on shutdown.
4. `start()` creates a Vert.x `Router`, installs routes, listens on the configured host and port, and sets `running` only after the bind succeeds.
5. `stop()` runs the graceful drain (Phase 4), then closes the public listener.

Important: the lifecycle bean's phase is `Integer.MAX_VALUE`, so the listener starts last and stops first, before the Vert.x instance is closed.

### Configuration

`VertxProperties` contains host, port (0 = ephemeral), NARU and twin URLs, profile id, a `security` block (per-role tokens plus the original desktop/browser policy inputs), a `peers` block (pools, deadlines, breaker) and `demoEnabled`.

Environment variables use the contract names:

- `VERTX_HOST`, `VERTX_PORT`, `NARU_HTTP_URL`, `TWIN_URL`, `NARUPROF_PROFILE_ID`
- `GATEWAY_TO_VERTX_TOKEN`, `RENDERER_TO_VERTX_TOKEN`, `VERTX_TO_NARU_TOKEN`, `VERTX_TO_TWIN_TOKEN`
- `LH_DESKTOP_API_SECRET`, `LH_DESKTOP_SERVER`, `LH_ALLOWED_HOSTS` (same meaning as in LearnHarness)

Startup fails if the profile id or any token is missing. The `dev` profile supplies placeholders.

### Public route dispatch

`VertxHttpServer.start()` constructs a Vert.x `Router` and installs routes in priority order.

Health routes are local and do not cross a peer boundary:

- `/internal/health/live` proves the process is running.
- `/internal/health/ready` proves route installation completed.

`/demo` serves a Java-internal classpath HTML resource.

`/api/naruprof/twin/summary` calls `facade.twinSummary()` instead of the generic NARU forward.

Every `/api` request first passes `admit(...)`: correlation id, access log, then `PublicAccessPolicy` (401 without a service bearer, 403 with the original LearnHarness refusal text). Then it calls `forward(...)`, except the twin route. `/api/jobs` is forwarded like everything else: its 400/405 answers belong to NARU.

### Framework-independent request contract

`FacadeRequest` holds:

- `HttpMethod`.
- Path.
- Ordered `QueryParameter` values.
- Ordered `Header` values.
- `RequestBody`.

It does not hold Vert.x types.

`FacadeResponse` holds:

- HTTP status.
- Ordered headers.
- `ResponseBody`.

This separation allows NARU and Twin clients to implement the same facade contracts without exposing Vert.x networking types to the application service.

### Public request translation

`PublicRequestTranslator.translate(context)` reads the `RoutingContext` and creates a `FacadeRequest`.

Method:

1. Read `HttpServerRequest.method()` and convert it by name.
2. Read `request.path()`.
3. Read duplicate ordered query entries from `context.queryParams()`.
4. Read duplicate ordered headers.
5. Wrap `HttpServerRequest` in a `RequestBody` publisher.

The body wrapper is lazy: subscribing to `RequestBody` is what starts stream integration.

`RequestPublisher.install()` synchronously:

- Calls `request.pause()`.
- Registers `request.handler(...)`.
- Registers `request.endHandler(...)`.
- Registers `request.exceptionHandler(...)`.

This is important. It prevents a finite request body finishing before its event handlers are installed.

When Java `Flow` asks for data:

- The publisher stores pending demand.
- It schedules `request.fetch(amount)` on the original Vert.x request context.
- It never requests data on an arbitrary thread/context.

When Vert.x receives a buffer, it sends `ByteBuffer.wrap(...).asReadOnlyBuffer()` to the Java subscriber.

If the public request ends, it sends `onComplete()`.
If it fails, it sends `onError(...)`.
If downstream cancellation occurs, it calls `request.pause()` and ignores later bytes.

### Public response writing

`PublicResponseWriter.write(...)` applies status and headers to the public `HttpServerResponse`, then uses `response.send(ResponseReadStream)`.

`ResponseReadStream` implements Vert.x `ReadStream<Buffer>` and adapts a Java `ResponseBody`.

The flow is:

1. Vert.x calls `handler(...)`.
2. Vert.x installs its data/end/exception handlers.
3. The bridge subscribes to `ResponseBody`.
4. It requests one Java `Flow` item initially.
5. Vert.x calls `pause()`, `resume()`, or `fetch(...)` based on downstream socket pressure.
6. Each Java `ByteBuffer` becomes a Vert.x `Buffer`.
7. The subscriber can request the next item after writing.

If the public browser closes the response:

- `closeHandler(...)` calls `body.cancel()`.
- The bridge unsubscribes or cancels the upstream Java body.
- Vert.x does not continue delivering response bytes to a closed client.

### Thin application service

`DefaultPublicApplicationFacade` contains no turn logic. It has two paths:

- `forward(request)` → `NaruFacade.exchange(request)`.
- `twinSummary()` → `TwinSummaryFacade.summary()`.

This is the orchestration boundary: route selection belongs in the public server, application decisions belong in NARU, and profile projection belongs in Twin.

### NARU peer client

`NaruHttpClient.exchange(...)`:

1. Validates the request.
2. Resolves the path against the configured NARU base URL.
3. Adds ordered query values.
4. Creates a raw Vert.x `HttpClientRequest`.
5. Copies public headers into the private request.
6. Registers response and exception handlers.
7. Sends `RequestReadStream(request.body())`.
8. Completes the future with headers and a streaming `HttpResponseBody`.

The future completes once NARU response headers arrive. It does not wait for the full SSE body.

This is necessary for SSE: the public response can start before the turn settles.

### NARU request stream

`RequestReadStream` adapts Java `RequestBody` to Vert.x `ReadStream<Buffer>`.

Key state:

- `paused = true` initially.
- `subscribed` means the Java publisher assigned a subscription.
- `completed` means the Java body has emitted completion.
- `endHandler` remembers Vert.x end notification.

If Java completion occurs before Vert.x registers `endHandler`, `completed` preserves it. When `endHandler` is later registered, the bridge emits completion immediately.

The class does not buffer unbounded request data.

### NARU response stream

`HttpResponseBody` is the reverse bridge.

It receives raw chunks from Vert.x `HttpClientResponse` and stores them in `ArrayDeque<ByteBuffer>`.

The bounded policy is:

- Maximum eight buffered chunks.
- When the queue reaches eight, the upstream HTTP response is paused.
- When downstream Java demand is present and the queue is below eight, the upstream response resumes.
- ByteBuffer values are delivered only when Java demand is positive.
- Completion is delivered only after the upstream end event and buffer drain.
- Failure ends with `onError(...)`.

The queue protects the Java bridge from an unbounded upstream response.

The bridge does not inspect SSE contents. It forwards bytes as chunks, preserving `[DONE]`, blank lines, and `turn-settled` semantics for the public consumer.

### Twin peer client

`TwinHttpClient` creates a private HTTP request to:

```text
GET /internal/v1/profiles/{profileId}/summary
```

The profile ID comes from trusted startup configuration, never a public query parameter or header.

The private credential is put in the Authorization header.

The client parses exactly the six required summary fields and maps status/revision failures to `PeerFailure` rather than inventing a profile summary.

### Failure mapping

NARU and twin failures are mapped separately:

- NARU, before headers: `UNAVAILABLE`/`DEADLINE_EXCEEDED` → `503 {"code":"naru_unavailable"}`; anything else → `502 {"code":"naru_bad_gateway"}`.
- NARU, after headers: the connection is reset (the status cannot change).
- Twin: `NOT_FOUND` → `404 {"code":"twin_missing"}`; unavailable/deadline/breaker open → `503 {"code":"twin_unavailable"}`; invalid answer or wrong profile → `502 {"code":"twin_invalid_response"}`.

Before response headers, `NaruHttpClient` maps an unreachable peer to `UNAVAILABLE`.

After response start, stream transport failures must be handled by downstream stream recovery, not by replacing a successful HTTP status with a JSON error.

### Lifecycle and shutdown

`VertxHttpServer.start()`:

1. Rejects duplicate start calls.
2. Builds routes.
3. Starts the HTTP server.
4. Sets route readiness on success.
5. Throws `IllegalStateException` on bind failure.

`stop()` sets readiness/running false and closes the public server.

Bind failures such as `Address already in use` indicate a duplicate listener, not a route or contract failure.

## 12. Static demo explanation

The static demo is separate from production peer behavior.

It is a browser-only fixture:

- Browser A starts `fixtureEvents`.
- Browser A stores its partial state in `localStorage`.
- Browser A marks the fixture disconnected.
- Browser B reads the same origin/profile `localStorage`.
- Browser B requires both `active` and `disconnected` flags.
- Browser B replays the two partial events.
- Browser B emits one settled event and `[DONE]`.

This uses `localStorage` because Browser A and Browser B must share the same browser profile and origin.

It does not exercise `/api/chat` or `/api/chats/:id/stream`. It demonstrates only the UI-visible milestone contract.

If asked whether this proves real NARU reattachment, answer correctly:

- It proves the demo presentation.
- It proves the browser workflow.
- The separate Java HTTP fixtures prove the real transport behavior.
- It does not prove a live inference model or live NARU turn owner.

## 13. Test map

Use this map when asked what a test proves.

### Contract boundary test

`ContractBoundaryTest` uses ArchUnit (8 rules) to enforce the Pyramid layering:

- contracts depend on no Vert.x, Spring or implementation package;
- the web adapter reaches peers only through the published facade (never the service implementation or the clients);
- the application service is free of Vert.x and of the adapter and clients;
- the private clients never reach up into the web adapter or the service;
- only the assembly references the concrete clients and the service implementation;
- adapter, service, clients and contracts carry no Spring types (wiring lives in the assembly);
- nothing outside the assembly depends on it.

Each new rule was mutation-checked (re-adding a Spring stereotype to the service fails the build).

### Public request translator test

`PublicRequestTranslatorTest` proves:

- Method, path, ordered query values, and duplicate headers survive translation.
- Java `Flow` demand becomes Vert.x `fetch(amount)`.

### Public response writer test

`PublicResponseWriterTest` proves:

- Status and headers reach the public response.
- Response chunks reach the browser.
- Downstream close/cancellation cancels the body.

### Twin HTTP client test

`TwinHttpClientTest` proves:

- Private summary URL construction.
- Authentication header behavior.
- Six-field parsing.
- 404 and 503 mapping.

### NARU HTTP client test

`NaruHttpClientTest` proves:

- Request method, path, duplicate query values, headers, and finite body forwarding.
- Public POST can reach a peer and receive a response.
- Partial response delivery can arrive before settlement.
- Final settlement completes the stream.
- Disconnect and reattachment chain behavior at the HTTP boundary.

### End-to-end facade test

`FacadeEndToEndTest` (real server → facade → NARU client → `ScriptedNaruPeer`) proves:

- The two-window disconnect/reattach milestone with exactly one settlement per window.
- 409 overlap, binary and 204 pass-through.
- A byte-exact relay across UTF-8 and `[DONE]` packet splits.
- A reset after a mid-stream failure, and 503 `naru_unavailable` before headers.
- Early-disconnect release, and no pool starvation with 12 long-lived streams.
- Private-hop header hygiene.

### Public access policy test

`PublicAccessPolicyTest` covers the service bearer, renderer limits, the Host allow-list (localhost, IPv6, `LH_ALLOWED_HOSTS`), cross-site writes, the desktop capability (including the documents route) and the read-only twin route.

(`TurnReattachmentFixtureTest` was removed. It exercised only its own in-test fake.)

### Public HTTP server test

`VertxHttpServerTest` proves:

- Twin summary JSON shape.
- Chat admission forwarding.
- SSE headers and admission response preservation.
- Stream reattachment forwarding.
- `/api/jobs` is forwarded unvalidated (NARU owns the outcome).
- `/demo` resource and static milestone content, and that it is hidden unless enabled.

## 14. Likely interview questions

### “Why does Vert.x not own turns?”

Because turn execution, persistence, replay, settlement, and abort decisions belong to NARU. Vert.x must forward transport and expose SSE; duplicating those responsibilities would create two inconsistent sources of truth.

### “What does backpressure mean here?”

The slow downstream subscriber or socket must reduce upstream work. Vert.x `pause()`, `fetch()`, and Java `Flow.Subscription.request(...)` coordinate demand instead of an unlimited buffer or unrestricted `resume()`.

### “Why is response demand capped at eight chunks?”

Eight is a bounded high-water mark. It keeps enough partial SSE data responsive while preventing unbounded queue growth. It is also larger than one chunk, which was previously insufficient to reliably observe later peer end events.

### “Why are Java `Flow` types used inside transport contracts?”

They provide a framework-independent backpressure contract. Vert.x-specific reads/writes stay inside adapters.

### “Why preserve ordered duplicate query values?”

LearnHarness may distinguish repeated parameters. Replacing them with a map or sorting them could change semantics.

### “Why does `POST /api/chat` return headers before final settlement?”

The NARU client creates `FacadeResponse` when response headers arrive and wraps the response body. The public writer sends SSE headers immediately, while the body bridge streams until the peer completes.

### “What happens when one browser disconnects?”

At a real NARU layer, cancellation detaches only that subscriber view. NARU continues the server-owned turn. Vert.x cancels downstream demand for that public view but must not reset or abort NARU unless the explicit abort route is called.

### “What happens when Browser B attaches?”

At a real NARU layer, the reattachment route asks NARU for replay and live subscription. NARU sends compact active state, subsequent live events, `turn-settled`, and `[DONE]` once.

### “What is static in the demo?”

The browser text, partial events, settled answer, and `[DONE]` are static fixture values. The page does not use a model or peer.

### “What is not yet implemented?”

The route-inventory contract suite, streaming upload limits, slow-socket tests, complete Twin/Ditto integration, Kong launcher, real renderer adaptation, and Electron integration remain outside the current milestone. See REVIEW.md §4.
