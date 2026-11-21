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
