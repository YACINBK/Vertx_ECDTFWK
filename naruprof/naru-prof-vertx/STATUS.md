# NaruProf Vert.x Module Status

## 1. Purpose

This module implements the Java/Spring Boot/Vert.x compatibility facade for the NaruProf project. Its responsibility is to keep the public LearnHarness HTTP and SSE behavior on the edge while forwarding application decisions to NARU and profile projections to the Twin/Ditto side.

The ownership boundary is deliberate:

- **Vert.x owns the public HTTP/SSE transport facade.**
- **NARU owns chat admission, turn execution, persistence, replay, settlement, and abort decisions.**
- **Twin/Ditto owns projected profile summaries.**
- **Kong owns public origin, proxying, launcher, supervision, and integrated packaging.**
- **Vert.x must not become a second NARU backend.**

The current implementation is a working transport milestone with fixture coverage and a static two-browser demonstration. It is not yet the complete production integration or the final renderer/Electron implementation.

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

- Live/ready health endpoints.
- Twin profile summary route.
- `/api/jobs` validation.
- Explicit NARU stream reattachment route.
- General `/api/*` forwarding.
- Static `/demo` milestone page.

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
- Transparent general `/api/*` forwarding.
- Twin profile summary forwarding.
- `/api/jobs` chat ID validation and forwarding.
- `POST /api/chat` admission forwarding.
- `GET /api/chats/:id/stream` reattachment forwarding.
- Static `/demo` milestone page.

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

The NARU response bridge uses bounded buffering:

- Maximum buffered chunk count: eight.
- The upstream response resumes below the high-water mark.
- The upstream response pauses at or above the high-water mark.
- Java `Flow` demand controls downstream delivery.
- Downstream cancellation resets the upstream response.
- Partial and final SSE data remain distinct.

The implementation deliberately avoids an unrestricted `resume()` policy.

### Reattachment semantics

The deterministic reattachment fixture proves the conceptual contract:

1. One view subscribes and receives partial output.
2. That view cancels.
3. Cancellation does not settle or abort the turn.
4. A second view subscribes.
5. The second view receives replayed output and exactly one settlement.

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

timeout 120s mvn -q clean test
```

The final observed focused and full-suite validation was successful:

```text
28 tests
0 failures
0 errors
```

## 6. Launching the static demo

Only the Vert.x module is needed for the static demo:

```bash
cd /mnt/data/Vertx_ECDTFWK/Vertx_ECDTFWK/naruprof/naru-prof-vertx

export JAVA_HOME=/home/yacin/.local/opt/jdk-25
export PATH="$JAVA_HOME/bin:/home/yacin/.local/opt/apache-maven-3.9.11/bin:$PATH"

mvn spring-boot:run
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

mvn spring-boot:run
```

### Live verification

```bash
curl http://127.0.0.1:8081/internal/health/live
curl http://127.0.0.1:8081/internal/health/ready
curl http://127.0.0.1:8082/api/jobs?chatId=test
```

A live turn also requires LearnHarness to have a valid strong model/provider configuration. That configuration is outside the demo and must not be represented as a Vert.x responsibility.

## 8. Current boundaries

Complete in the current implementation:

- Framework-independent contracts.
- Spring and Vert.x composition root.
- Typed configuration.
- Public request/response adapter.
- Real NARU HTTP client.
- Real twin HTTP client.
- Chat admission forwarding.
- Stream reattachment forwarding.
- Jobs validation.
- Bounded response buffering.
- Finite public request completion.
- Real HTTP partial-SSE and reattachment fixtures.
- Deterministic reattachment fixture.
- Static two-browser milestone demo.

Not yet complete:

- Full LearnHarness route inventory.
- `/api/activity/abort`.
- Authentication and trusted-origin/desktop checks.
- Circuit breakers and peer deadlines.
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
- Internal peer credentials remain private.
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
- [DefaultPublicApplicationFacade.java](src/main/java/org/naruprof/vertx/service/DefaultPublicApplicationFacade.java)
- [index.html](src/main/resources/demo/index.html)

Verification:

- [VertxHttpServerTest.java](src/test/java/org/naruprof/vertx/adapter/VertxHttpServerTest.java)
- [NaruHttpClientTest.java](src/test/java/org/naruprof/vertx/client/NaruHttpClientTest.java)
- [TurnReattachmentFixtureTest.java](src/test/java/org/naruprof/vertx/adapter/TurnReattachmentFixtureTest.java)
- [ContractBoundaryTest.java](src/test/java/org/naruprof/vertx/architecture/ContractBoundaryTest.java)

Authority documents:

- [Vert.x assignment](implementation-prompts/02-naru-prof-vertx.md)
- [Integration contract](implementation-prompts/contracts/integration-v1.md)
- [LearnHarness route inventory](implementation-prompts/contracts/learnharness-routes.md)

## 11. Code-reading guide

Use this section when asked to explain a part of the implementation. Start with the ownership rule, then describe the exact method path and state transitions.

### Spring startup

`VertxFacadeApplication` is the composition root:

1. Spring creates all `@Component` and `@Service` beans.
2. `@EnableConfigurationProperties(VertxProperties.class)` binds environment variables and `application.yml` values into a typed configuration record.
3. `VertxRuntimeConfiguration` creates the Vert.x instance and raw HTTP client beans.
4. `VertxHttpServer` implements `SmartLifecycle`.
5. Spring calls `start()` after beans are created.
6. `VertxHttpServer` creates a Vert.x `Router`, installs routes, listens on the configured host and port, and sets `running` only after the bind succeeds.
7. Spring calls `stop()` during shutdown, closing the public listener.

Important: `SmartLifecycle.getPhase()` returns `Integer.MAX_VALUE`, so the HTTP server starts late and stops early. This is used to keep route installation after other Spring wiring.

### Configuration

`VertxProperties` contains:

- Public host.
- Public port.
- NARU HTTP base URL.
- Twin HTTP base URL.
- Profile identifier.
- Twin credential.

Environment variables have the same names as the contract:

- `VERTX_HOST`
- `VERTX_PORT`
- `NARU_HTTP_URL`
- `TWIN_URL`
- `NARUPROF_PROFILE_ID`
- `VERTX_TO_TWIN_TOKEN`

The private NARU credential is also kept outside the public path. The current source includes the token in configuration wiring, but the public API must never reflect it.

### Public route dispatch

`VertxHttpServer.start()` constructs a Vert.x `Router` and installs routes in priority order.

Health routes are local and do not cross a peer boundary:

- `/internal/health/live` proves the process is running.
- `/internal/health/ready` proves route installation completed.

`/demo` serves a Java-internal classpath HTML resource.

`/api/naruprof/twin/summary` calls `facade.twinSummary()` instead of the generic NARU forward.

`/api/jobs` performs a chat ID guard before forwarding:

- Missing chat ID is `400`.
- Invalid characters are `400`.
- Valid chat ID enters `forward(...)`.

`GET /api/chats/:id/stream` is explicit so reattachment never passes through accidental generic route behavior.

Every remaining `/api/*` request calls `forward(...)`.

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

`VertxHttpServer.writeFailure(...)` maps peer failures to public HTTP:

- `NOT_FOUND` → `404`.
- `UNAVAILABLE` → `503`.
- Other peer failures → `502`.
- Unknown Java exceptions → `502 peer_failure`.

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

`ContractBoundaryTest` uses ArchUnit to ensure contract packages do not depend on:

- Vert.x types.
- Spring types.
- Concrete adapter classes.

This is why framework-independent contracts are safe shared-module dependencies.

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

### Turn reattachment fixture test

`TurnReattachmentFixtureTest` proves:

- Subscriber cancellation does not settle or abort the fixture turn.
- Reattachment replay contains partial state.
- Settlement is delivered exactly once.

### Public HTTP server test

`VertxHttpServerTest` proves:

- Twin summary JSON shape.
- Chat admission forwarding.
- SSE headers and admission response preservation.
- Stream reattachment forwarding.
- `/api/jobs` validation.
- `/demo` resource and static milestone content.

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

The final full route inventory, explicit abort forwarding, authentication/trusted-origin checks, complete Twin/Ditto integration, Kong launcher, real renderer adaptation, and Electron integration remain outside the current milestone.
