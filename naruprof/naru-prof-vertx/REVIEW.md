# naru-prof-vertx: milestone review (2026-11-23)

Scope: review of commits `5c4432d` and `d35df91` (the "public facade and two-browser demo" milestone) against
[the Vert.x assignment](implementation-prompts/02-naru-prof-vertx.md), the
[integration contract](implementation-prompts/contracts/integration-v1.md) and the
[route inventory](implementation-prompts/contracts/learnharness-routes.md). The review lists what was found,
what was fixed in this pass, and what remains. Test evidence: `mvn -o clean test` → **54 tests, 0 failures**
(before: 28). The suite was run 5× back-to-back with no failures after the fixes.

## 1. Verdict

The skeleton was sound: framework-free contracts, Java `Flow` bodies, a thin application service, a private
NARU client, a Spring-managed Vert.x lifecycle. But the milestone was **not yet proven through the facade**, and
several transport and trust defects contradicted the guardrails the STATUS document claimed to respect.
In particular, internal credentials did **not** stay private, the listener was exposed on all interfaces, and
the facade would hang once a few windows were open. All defects below marked **Fixed** are fixed and covered
by tests. Everything in §4 is still open.

## 2. Defects found and fixed

| # | Severity | Finding | Guardrail / contract clause | Fix | Evidence (test) |
|---|---|---|---|---|---|
| 1 | Critical | Public listener bound **0.0.0.0** despite `host: 127.0.0.1`: `listen(port)` ignores the options host in Vert.x 4. The private facade was reachable from the network. | "Production desktop assembly allocates private endpoints"; Kong owns the public origin | `listen(port, host)` | `VertxFacadeApplicationTest.bindsOnlyTheConfiguredLoopbackInterface` |
| 2 | Critical | **Connection pool of 5 per NARU endpoint** (Vert.x default, shared client). Two windows × (`/api/events` + turn stream + side chat) exhaust it; every later request queues forever or is refused. | "Prove a slow connection leaves another chat responsive" | Dedicated per-peer clients in the assembly; NARU pool 256 (configurable), twin pool 8 | `FacadeEndToEndTest.longLivedStreamsFromManyWindowsDoNotStarveOtherRequests` (verified to **fail** with a pool of 5) |
| 3 | Critical | *(Corrected in Phase 1: the original-context headers are forwarded again; see PLAN.md Phase 1, finding 1.)* **Credentials forwarded to NARU**: caller `Authorization`, the desktop window capability secret, `Host`, `Cookie`, `X-Forwarded-*` and hop-by-hop headers all crossed the private hop. No `VERTX_TO_NARU_TOKEN` was sent. | "strip incoming internal credentials before making authenticated calls to peers"; "Service credentials stay in server processes" | `PeerHeaders`: strip hop-by-hop + `Connection`-nominated headers, credentials, capability, forwarding metadata; add `Authorization: Bearer VERTX_TO_NARU_TOKEN`; strip hop-by-hop on responses | `FacadeEndToEndTest.privateHopCarriesOnlyTheVertxCredentialAndPreservesTheQuery` |
| 4 | Critical | **No authentication / public-boundary policy** at all. Anyone reaching the port could call every API. | Step 4 of the assignment; contract "Profile, addresses and trust" | `PublicAccessPolicy`: gateway vs renderer bearer (constant-time); renderer limited to SSR reads; port of `proxy.ts` + `desktop-access.ts` (desktop capability ≥ 64 chars, browser Host/DNS-rebinding check, cross-site write check using Kong's trusted `X-Forwarded-Proto`), identical 403 bodies + `Cache-Control: no-store`; applied to the streamed documents route too | `PublicAccessPolicyTest` (7 cases) |
| 5 | High | **NARU failures answered with twin error codes** (`{"code":"twin_unavailable"}`), no content type. | "map an unreachable NARU facade to a clear unavailable response" | Separate mapping: `503 {"error":…,"code":"naru_unavailable"}` / `502 naru_bad_gateway`, JSON, `no-store` | `FacadeEndToEndTest.unreachableNaruBeforeHeadersIsAClearUnavailableResponse` |
| 6 | High | **Mid-stream upstream failure looked like a clean end.** `response.send(ReadStream)` pipes with `endOnFailure=true`, so a truncated SSE ended normally and the renderer would not run recovery. A later failure would also try to write a JSON error over a started response. | "After headers, signal transport failure so the existing client can run its bounded recovery" | Explicit pipe with `endOnFailure(false)` → `response.reset()`; failure writer resets if headers were already written | `FacadeEndToEndTest.upstreamFailureAfterHeadersIsATransportFailureNotACleanEnd` |
| 7 | High | **Upstream leak when the caller leaves before NARU headers.** The pending private request (e.g. `/api/events`) was never released. | "An aborted downstream response must release its upstream subscription" | Close handler cancels the pending exchange; `NaruHttpClient` resets the private request on cancellation (contract documented on `NaruFacade`) | `FacadeEndToEndTest.callerLeavingBeforePeerHeadersReleasesTheUpstreamRequest` (this test found the bug) |
| 8 | High | **Vert.x duplicated NARU logic**: `/api/jobs` chatId validation + a custom `405 Allow: GET`. That makes Vert.x a second backend, and the 405 shape diverges from Next/NARU. | "Vert.x must not become a second NARU backend"; NARU owns "all application decisions" | Removed; Vert.x forwards. Only the Vert.x-owned twin route answers its own 405 | `VertxHttpServerTest.forwardsJobsRequestsUnvalidated…`, `…forwardsJobsMethodRefusalToNaru` |
| 9 | Medium | **Bind failure swallowed**: the exception was thrown inside an async callback; Spring reported success with no listener. | Readiness must mean "listener and route table installed" | `start()` waits for the bind (bounded) and throws | `VertxFacadeApplicationTest` |
| 10 | Medium | `closeHandler` **reset the upstream after a completed response** (keep-alive close). `exceptionHandler` fed public socket errors *into* the source stream. | Correct cancellation semantics | Cancel only while non-terminal; socket errors cancel upstream | covered by E2E disconnect tests |
| 11 | Medium | **Re-subscription bugs**: the Vert.x pipe clears `handler(null)` on completion, which re-subscribed request/response bodies; the translator silently replaced a second subscriber. | Reactive Streams rule §1.9 / single-subscriber bodies | Guards in all three bridges; second subscriber gets `onError` | full suite |
| 12 | Medium | Bodyless GETs were sent upstream **chunked**; NARU base path dropped by `URI.resolve`; `URI.create` could throw on raw paths; `+` used for spaces. | Preserve "path, escaped parameters, ordered query values" | `end()` when there is no entity; base path kept; raw path passed through; RFC 3986 `%20` | `…privateHopCarriesOnlyTheVertxCredential…` |
| 13 | Medium | Twin client: **no deadline, no circuit breaker, no retry policy**; did not check the answer was for the configured profile. | "per-peer deadlines and circuit breakers that isolate a Ditto failure"; "Retry only safe reads before delivery" | 2 s total deadline; one retry on transport failure within the deadline; consecutive-failure breaker (twin 404/503 answers do not trip it); profile fence | `TwinHttpClientTest` (+4 cases). A race between idle-timeout and deadline found by repeated runs was fixed. |
| 14 | Medium | `ProfileSummary` used `Character::isDigit` (accepts non-ASCII digits) and had no uint64 bound. | "Validate bounds and compare numerically" | ASCII digits + ≤ 18446744073709551615 | `ContractTypesTest.profileSummaryAcceptsUint64DecimalsOnly` |
| 15 | Medium | Development defaults (`profile-id: development`, `development-twin-token`) in the **base** config. A packaged build would start with a guessable token and a non-UUID profile. `/demo` was always exposed. | "No credentials in fixtures…"; one provisioned UUID per installation | Base config fails closed when any credential is missing; `application-dev.yml` holds placeholders; `/demo` only when `demo-enabled` | smoke test: startup refuses without `GATEWAY_TO_VERTX_TOKEN` |
| 16 | Low | No access logging. | "Log correlation, path template, duration and status without …paths to learner files…" | `naruprof.vertx.access` logger: correlation id (validated `X-Request-Id` or generated, forwarded to NARU and echoed), route **template** from the inventory, status, duration, complete/disconnected | smoke run output |
| 17 | Low | ArchUnit covered only "contracts are framework-free", and included test classes. | "Include ArchUnit rules for web → facade, private DAL and assembly wiring" | 5 rules: contracts pure; adapter ↛ client/service; service ↛ Vert.x/adapter/client; client ↛ adapter/service; only assembly wires concrete clients | `ContractBoundaryTest` |
| 18 | Evidence | `TurnReattachmentFixtureTest` exercised **only its own in-test fake** (no production class), and the `/demo` page is localStorage-only and never touches Vert.x. Neither proved the milestone. | "Implement and test it using fixture peers" | Replaced by `FacadeEndToEndTest.twoWindowsDisconnectReattachAndEachShowExactlyOneSettledAnswer`: real Vert.x server → facade → NARU client → scripted NARU peer (separate Vert.x instances) | see test |

### What the milestone test now proves (transport level)

Create chat → admit (`200 {"ok":true}`) → windows A and B attach to `GET /api/chats/chat_1/stream` → partial
reaches both → **A disconnects** → NARU sees the subscriber released, turn still running, **zero aborts** →
B keeps receiving → **A reattaches** and gets the compact replay → settlement → A and B each contain
exactly **one** `turn-settled`, one copy of the answer, one `data: [DONE]`, clean end → idle reattach returns
only the settled sentinel → only `POST /api/activity/abort` reaches the abort path. Also covered:
byte-exact relay of `[DONE]` and a UTF-8 character split across packets plus SSE comments and named events;
409 overlap pass-through; binary and 204 responses.

## 3. Behaviour changes to be aware of

- **Every `/api` call now needs a service bearer.** Kong must send `GATEWAY_TO_VERTX_TOKEN`. The renderer's SSR
  calls use `RENDERER_TO_VERTX_TOKEN` and may only `GET /api/settings`, `/api/themes`, `/api/chats/{id}`.
  Extend `PublicAccessPolicy.RENDERER_READS` if NARU exposes dedicated SSR read endpoints (liveness, compaction,
  turnError).
- **Local runs need the dev profile**: `mvn spring-boot:run -Dspring-boot.run.profiles=dev`, and curl calls need
  `-H "Authorization: Bearer dev-gateway-to-vertx"`.
- Kong must preserve the original `Host`, send `X-Forwarded-Proto`, forward `Origin`/`Sec-Fetch-Site`, and strip
  caller `Authorization`. Vert.x trusts `X-Forwarded-Proto` **only** after gateway authentication.
- Desktop mode is selected by `LH_DESKTOP_SERVER=1` or `LH_DESKTOP_API_SECRET`, as in the source. A secret
  shorter than 64 chars refuses every request, as in the source.
- **Cross-module note for NARU**: Vert.x no longer forwards the desktop capability, `Host` or caller
  credentials. NARU must trust the Vert.x bearer instead of re-running `apiRequestRefusal`.

## 4. Open work (not done in this pass), in recommended order

### 4.1 Finish the transport facade (assignment step 2–3)
1. **Route-inventory contract suite**: one scripted-peer test per row of `learnharness-routes.md` (46 rows),
   covering methods, explicit method refusals (e.g. the 7-method documents route), JSON/text/binary/empty/SSE
   variants, 404 unknown id, 412 stale plugin submission, 503 missing models.
2. **Streaming upload bounds** with the source's per-route limits. Count bytes in the request bridge and reset or
   413 at the limit; never buffer:
   - `/api/graph/import`: 25 MB ("Too big. Max 25 MB.")
   - `/api/plugins/[id]/documents/markdown`: 26 MiB body / 25 MiB file / 2 MiB converted markdown
   - `/api/subscriptions*`: 16 KiB
   - `/api/custom-provider`: 64 KiB

   Test exactly-at-limit and limit+1. Decide with the NARU team whether Vert.x enforces the limits, NARU does, or
   both (recommendation: both, with Vert.x as a coarse cap).
3. **Slow-socket tests**: slow upstream reads, slow downstream consumer (write-queue-full → upstream pause),
   early EOF, idle heartbeat on `/api/events` (25 s comment), reattach **before vs after** settlement races.
4. Malformed percent-encoding in a public query (Vert.x Web decoding may throw). Consider forwarding the
   **raw** query string verbatim instead of re-encoding decoded pairs.
5. A NARU circuit breaker for **non-stream** calls only (never mid-stream), and a header deadline for finite
   routes. Streams must stay unbounded after headers.
6. Logback configuration (`logback-spring.xml`) with a JSON or access appender and no-body guarantees.
   Readiness should additionally reflect peer configuration validity.

### 4.2 Fixture-driven demo
Replace the localStorage-only `/demo` with a page that drives the **real** facade routes against the scripted
NARU peer, e.g. `ScriptedNaruPeer` promoted to a `fixture` launcher module or a Spring profile. That gives a
human-visible demonstration of what `FacadeEndToEndTest` proves, and fixture timings to hand to Kong.

### 4.3 Renderer adaptation (assignment step 5): not started
- Adapt server-side imports in `app/layout.tsx` (`readThemeBoot`), `app/page.tsx` and `app/chat/new/page.tsx`
  (`readSettingsRecord`), and `app/chat/[id]/page.tsx` (`getChat`, `isTurnRunning`, `compactionInFlight`,
  `turnFailure`) to facade reads using `RENDERER_TO_VERTX_TOKEN`.
- Make sure no page or server action can still reach `src/server` (store/agent). Test the UI with legacy
  storage inaccessible.
- Compare first paint and direct navigation before and after. Collect linkable evidence for first-paint
  theme, pending plugin question/submit/reload, and the first stream frame before completion.
- Run the retained renderer suites first: `tests/{session-core,turn-recovery,server-events,browser-api-access,
  desktop-api,plugin-document-browser-access,side-thread-stream,dictation-flow,page-surface-integration}`.

### 4.4 Electron integration (assignment step 6): not started
Single origin from Kong's launcher; sender/window validation; capability injection; sandboxed preload;
protected subscription IPC; native helpers; update/shutdown with one supervisor per child. Provide a desktop
entry, a headless browser harness, and upgrade tests with temporary profiles. **An HTTP-only happy path leaves
the desktop milestone open.**

### 4.5 Integration with peers
- Run against the real NARU Servlet once available (`NARU_HTTP_URL`) and the real twin (`TWIN_URL`).
- Give Kong the facade's start command, env contract (§3), health endpoints and fixture timings.
- Note the profile-id fence: Vert.x rejects twin answers for a different profile (502 `twin_invalid_response`).

## 5. Files changed in this pass

Main: `VertxHttpServer`, `PublicResponseWriter`, `PublicRequestTranslator`, **new** `PublicAccessPolicy`,
**new** `RouteTemplates`, `NaruHttpClient`, `TwinHttpClient`, **new** `PeerHeaders`, **new** `PeerCircuitBreaker`,
`VertxRuntimeConfiguration`, `VertxProperties`, `ProfileSummary`, `NaruFacade` (javadoc), `application.yml`,
**new** `application-dev.yml`, `pom.xml` (`vertx-web-client` → test scope). Removed the unused
`UnavailableNaruFacade` and `UnavailableTwinSummaryFacade`.

Tests: **new** `FacadeEndToEndTest`, `PublicAccessPolicyTest`, `fixture/ScriptedNaruPeer`, `config/TestProperties`;
updated `VertxHttpServerTest`, `NaruHttpClientTest`, `TwinHttpClientTest`, `ContractTypesTest`,
`ContractBoundaryTest`, `VertxFacadeApplicationTest`. Removed the tautological `TurnReattachmentFixtureTest`.
