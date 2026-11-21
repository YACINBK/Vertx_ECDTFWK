# NaruProf integration contract v1

**Status.** Proposed design for the four implementation assignments. Distribute this file, the adjacent route inventory and the proto unchanged to all four agents. Paths below are relative to the workspace root. LearnHarness commit `cb25c8e49b85eed9e78315584731cad73a0118a6` supplies the compatibility baseline. Record implementation versions and contract changes explicitly. A peer must be able to build and run its contract tests with fixtures before another peer ships.

## Who owns each boundary

| Producer | Consumer | Wire and ownership |
| --- | --- | --- |
| Kong | Browser or Electron | One application origin. Reserve native and management paths, including `/api/2`, then send application `/api` and `/api/…` to Vert.x. Send page, asset and Next framework traffic to the renderer. |
| Vert.x | Kong and renderer | Own the public HTTP/SSE facade and next-page server-side read adapters. Vert.x serves the existing path, method, query, status, content type and event semantics. |
| NARU | Vert.x | Private Spring MVC/Servlet facade. For every row in the route inventory forward the original HTTP method, path including `/api`, query and entity. Preserve streaming and multipart bodies. All application decisions and canonical outcomes come from this facade. |
| NARU | Ditto module | Private gRPC `naruprof.learning.v1.LearningProjection` from the adjacent proto. Durable post-commit feed and consistent snapshot. |
| Ditto module | Vert.x | Private Servlet `GET /internal/v1/profiles/{profileId}/summary`. Vert.x exposes it as the additional read-only `GET /api/naruprof/twin/summary`, using the current profile from trusted configuration. |
| Renderer and desktop entry point | Learner | Vert.x team owns renderer and Electron integration. NARU team owns JS/native compatibility helpers for backend plugins, model transports and workers. Kong team owns integrated startup, shutdown, distribution assembly and version manifest. Ditto team supplies its pinned runtime stack and provisioning. |

Use Java/Spring Boot for application services. Use native Kong for proxying, a real Eclipse Ditto deployment for Things/Policies, and Vert.x for nonblocking transport. Keep the original renderer, desktop capabilities and supported plugin runtimes. They are client/driver assets within these four deliverables. Use a Java 25 toolchain for the local NARU reference and a compatible pinned Spring Boot release for Java assemblies. Each application has a standalone entry command, deterministic fake peers, a real-dependency integration profile, JUnit tests, readiness and Logback where it runs Java. Assemble vendor binaries with their own logging/configuration. Document prerequisites and supply example commands per OS.

## Application wire

Use the [route inventory](learnharness-routes.md) and source tests for all paths. For example, create via `POST /api/chats` with `{"title":"Fractions"}`, returning 200 and `{"id":"<id>","title":"Fractions"}`. A missing kind selects teaching. Submit `{"chatId":"<id>","input":{"type":"text","text":"Why is 1/2 equal to 2/4?"}}` to `POST /api/chat`. Pin the actual input discriminant to the source type and preserve its variants. An ordinary successful admission returns 200 and `{"ok":true}`. The pending-sibling branch can return a settled stream without starting inference. An overlapping turn returns 409. A stale plugin submission can return 412. Missing configuration returns the route's structured 503. Preserve distinct JSON, text, binary, empty and SSE response forms, including refusal bodies.

`GET /api/chats/{id}/stream` replays the compact active turn, then streams live frames. Each `message_update` replaces its slot. Terminate on the source wire with `data: [DONE]` and a blank line. Idle reattachment emits `turn-settled` and the sentinel, and may first report a save failure. `GET /api/events` sends named, ephemeral SSE events and a 25-second comment heartbeat. On reconnect its client refetches. Source behavior separately governs side-answer streams and explicit stop. All proxies must flush incrementally and preserve disconnect semantics.

## Profile, addresses and trust

The initial deployment is one local LearnHarness profile per installation instance. Provision an opaque UUID once and persist it through restarts. Configure the same `NARUPROF_PROFILE_ID` in the Java assemblies. Public request parameters or headers cannot select a profile. Restore the identity with its data. A newly initialized profile receives a fresh UUID. Keep all profile databases, graph records, checkpoint stores, private service credentials and provider auth material local.

| Logical setting | Development default | Purpose |
| --- | --- | --- |
| Public origin | http://127.0.0.1:8080 | Kong, browser entry |
| RENDERER_URL | http://127.0.0.1:3000 | Internal renderer, pages/assets |
| VERTX_URL | http://127.0.0.1:8081 | Compatibility facade |
| NARU_HTTP_URL | http://127.0.0.1:8082 | Internal LearnHarness HTTP contract |
| NARU_GRPC_TARGET | 127.0.0.1:9092 | Projection snapshot/watch |
| TWIN_URL | http://127.0.0.1:8083 | Twin facade |
| DITTO_API_BASE | private Ditto origin + /api/2 | Native gateway used by twin service |

Production desktop assembly allocates private endpoints and passes actual addresses to dependents. Container profiles use private service DNS. Reserve the shared public origin for Kong. Expose Java health/readiness on private management surfaces only. Use per-launch service credentials injected through protected launcher configuration (HTTP/gRPC authorization metadata, separate audience/secret per peer role). The edge removes caller-supplied internal identity headers and credentials. Preserve the existing desktop window capability and browser host/origin policy at the public boundary, including streamed document conversion. Vert.x checks the original public request context from a trusted gateway or authenticated renderer SSR caller. Its private call to NARU carries a Vert.x service credential. Do not derive the public origin from arbitrary forwarded headers. The desktop subscription helpers keep refresh credentials in Electron main. No credentials in fixtures, application logs, twins, SSE or URLs.

## Independently testable launch and request conventions

Each module supplies a standalone start command and an integrated command that accepts the settings above. The integrated launcher owns version selection, port assignment and secret distribution. The three Java services expose private `GET /internal/health/live` and `GET /internal/health/ready` returning 200 or 503. Liveness describes the running process. NARU readiness requires durable storage and an initialized runtime. A fresh profile without model keys can still open Settings. Vert.x readiness requires that its local listener and route table are installed. Ditto readiness requires an authenticated native read and an initialized projection (a confirmed tombstone also completes initialization). Kong's launcher checks the upstream readiness privately. It can open the application once the renderer, Vert.x and NARU are ready while Ditto catches up.

For HTTP service hops use `Authorization: Bearer <role secret>`. Supply `GATEWAY_TO_VERTX_TOKEN`, `RENDERER_TO_VERTX_TOKEN`, `VERTX_TO_NARU_TOKEN`, `VERTX_TO_TWIN_TOKEN` and `TWIN_TO_NARU_TOKEN` to just the named peers. gRPC uses lowercase `authorization` metadata. Kong removes external Authorization and forwarding metadata, sets its private credential, preserves the original Host and generates a trusted `X-Forwarded-Proto`. Forward the browser's Origin and Sec-Fetch-Site for the original checks. A direct SSR call uses its distinct renderer credential and only reads data needed by the four page/layout entry points. Vert.x reconstructs the public browser context only for the trusted Kong caller. For desktop client calls validate the original `x-learnharness-desktop` capability before delegation. Service credentials stay in server processes. Use Kong and Vert.x fixtures for all three cases: a browser request, a trusted desktop window, and an authenticated server-rendered read.

## Projection and recovery

The [gRPC contract](learning_projection_v1.proto) is fenced to the configured profile. An existing empty profile at revision 0 has four zero counts. Teaching includes chats with missing kind. Count distinct surviving stored propositions and stored argument chains after canonical merge, independently of canvas geometry, search filters or mastery. Bump a transactional per-profile counter for a changed summary or deletion. Store its complete replacement in the same JPA transaction as the authoritative change. Serialize counter allocation through commit to prevent gaps/inversions; concurrent chat or graph updates must yield a snapshot and revision from the same commit. Imports, deletions and migration participate. A deleted profile retains a durable tombstone; subsequent profiles receive different IDs.

`Watch(after_sequence=n)` replays revisions greater than n in order, then tails live changes. Subscribe and backfill without a gap. Redelivery on reconnect is allowed. Return OUT_OF_RANGE for expired or ahead-of-head cursors; consumers take a fresh GetSnapshot and resume from that version. A retained deletion snapshot permits cleanup after long downtime. Unknown profile gives NOT_FOUND. Wrong caller gives UNAUTHENTICATED/PERMISSION_DENIED. UNAVAILABLE and deadline exhaustion are transient. A watcher that cannot keep up disconnects and resumes. Local UI notification or Vert.x event-bus delivery cannot acknowledge a projection update.

Example contract trace for the same profile: snapshot 0 = (0,0,0,0), create a teaching chat → 1 = (1,0,0,0), create a practice chat → 2 = (1,1,0,0), merge two distinct propositions and one chain in one commit → 3 = (1,1,2,1). Replay 2 after applying 3 must leave 3 intact. A policy-authorized read of the twin facade for revision 3 returns HTTP 200 and the following body. All counters and revision use unsigned decimal strings in facade JSON and in Ditto properties for lossless interchange. The gRPC fields use uint64. Validate bounds and compare numerically.

```json
{"profileId":"f7933216-20db-49cb-90e0-3a9d5396966d","sequence":"3","teachingSessions":"1","practiceSessions":"1","propositions":"2","reasoningChains":"1"}
```

A 200 describes the applied revision and may lag. Return 503 with `{"code":"twin_unavailable"}` while bootstrapping or when unable to read Ditto, and 404 with `{"code":"twin_missing"}` after a confirmed deletion. Vert.x preserves the body. Ordinary learning and canonical graph reads work during a twin outage. For recovery tests, drive a profile retirement through an internal fixture or maintenance operation. No public profile-deletion API is required.

## Integrated acceptance

Kong's agent owns the full-system test harness. The others ship their real service, reproducible version pins, fixture peer and contract tests. Start on an isolated data directory with a scripted model and actual NARU, Kong, Vert.x and Ditto engines. Create a chat, submit text, see a partial before settlement, detach, reattach, answer, settle, reload the saved lesson and inspect the graph. Independently create practice and confirm its evidence stays in the session. Import a notes fixture, verify the canonical graph, read the twin through Kong and compare the revision and counts. Stop Ditto, continue learning, restart, and wait for the new revision with a bounded timeout. Repeat with a process crash after a twin write and before checkpoint persistence. Run using only fixture credentials. Report each test result and list real-provider/platform checks that require separate access.
