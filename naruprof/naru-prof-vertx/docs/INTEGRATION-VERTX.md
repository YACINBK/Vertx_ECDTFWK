# FINAL — Vert.x + renderer — Ubuntu 24.04 LTS

You own `naru-prof-vertx`, including its renderer. Change and test the implementation so it matches this handoff. Editing descriptions alone does not complete the task. Preserve Pyramid Architecture, existing product behavior and pinned versions. Inspect your code before changing it and retain compliant behavior. Do not move NARU's learning logic into the facade or modify another module's implementation.

## How to use this file

This is the final, self-contained handoff to send to this module owner and their coding agent. Implement the changes in your existing module repository. The appendices include the complete public route inventory and proposed tailnet policy, so other workspace documents are not required to understand this assignment. Use your repository's existing LearnHarness handlers/tests for detailed feature payload semantics; this handoff does not authorize changing those payloads. If older local descriptions disagree on the integration wiring, use the explicit corrections here and report any remaining conflict. The shared proto and route names must remain unchanged.

The team topology is fixed: **NARU on its owner's Linux computer, Vert.x and renderer on Ubuntu 24.04 LTS, Kong on Windows, twin/native Ditto on a second Windows computer.** All computers join the same Tailscale tailnet. The NARU owner already has Tailscale installed and will coordinate the test run. No real IP addresses or secret values are fabricated in this file; obtain the real addresses and agreed fixture credentials before launch.

## Correct the implementation

### Addressing, authentication and browser context

| Setting | Meaning |
| --- | --- |
| `VERTX_HOST`, `VERTX_PORT` | Local facade bind address; use this computer's Tailscale IPv4 and port 8081 for the team run |
| `NARU_HTTP_URL` | Remote NARU origin `http://<NARU_TS_IP>:8082`, not port 9090 |
| `TWIN_URL` | Remote twin facade `http://<DITTO_TS_IP>:8083`, not native Ditto `/api/2` |
| `VERTX_URL` in the renderer | This facade's reachable address; if it listens only on the Tailscale IP, SSR cannot call 127.0.0.1 |
| `NARUPROF_PROFILE_ID` | The UUID already installed by NARU, also used by the twin; never selected by a browser parameter/header |
| `GATEWAY_TO_VERTX_TOKEN` | Kong caller authentication |
| `RENDERER_TO_VERTX_TOKEN` | Distinct renderer SSR caller authentication, limited to permitted reads |
| `VERTX_TO_NARU_TOKEN` | The only bearer sent on facade → NARU HTTP calls |
| `VERTX_TO_TWIN_TOKEN` | The only bearer sent on facade → twin summary calls |

All four role tokens must match their peers' configuration and remain in server processes. Do not accept the renderer role for writes or expose tokens in client bundles. Strip inbound service credentials before replacing Authorization with the outgoing peer's one correct bearer.

Expose only exact private `GET /internal/health/live` and `GET /internal/health/ready` without a role token; all application reads remain authenticated. Readiness means the facade's listener and route table are installed. A twin outage must not make local facade readiness fail. Keep all `/internal` endpoints blocked through Kong.

Authenticate the Kong caller before trusting preserved Host and generated `X-Forwarded-Proto`. Enforce original browser Host/Origin/Sec-Fetch-Site rules and the desktop capability policy before delegation. NARU currently authenticates Vert.x; it does not repeat these browser checks. Set `LH_ALLOWED_HOSTS` to the actual public Kong names testers use, following your existing parser. Retain the original IP/localhost rules. Check writes using the browser's exact public origin, including port and scheme. Do not trust caller-supplied forwarding metadata on unauthenticated requests.

### Preserve the NARU HTTP contract

Install routes for every method/path pair in Appendix B; do not drop less-common method refusals or catch-all paths. For NARU-bound operations preserve the complete `/api` path, escaped parameters, ordered/repeated queries, content type, body, status, headers and response bytes. Preserve multipart `files`/`paths`, binary plugin assets and markdown downloads. Never answer a NARU error by falling back to the old Next API handlers or a local store.

The audited NARU currently implements 45 of the required 69 application method/path pairs. The missing 24 cover artifact UI, plugins/assets/document conversion, custom providers, subscriptions, Claude Code discovery, search and graph costs. They remain NARU implementation gaps. Test that your relay forwards those requests and preserves NARU's actual refusal; report them as blocked feature tests. Do not synthesize successful payloads or absorb backend ownership into Vert.x.

### Preserve each stream type

| Route | Required handling |
| --- | --- |
| `GET /api/events` | Named SSE events and roughly 25-second comment heartbeats; persistent notify/refetch channel |
| `GET /api/chats/{id}/stream` | Replay/live turn SSE, slot-replacing `message_update`, finite idle completion, exact `data: [DONE]\n\n` terminator |
| `POST /api/chat` | JSON admission or a settled SSE branch; choose streaming based on the upstream response rather than assuming JSON |
| `POST /api/chats/{id}/side-chats` | NDJSON side-answer stream |
| `GET /api/chats/{id}/side-chats/{threadId}` | NDJSON answer watch |
| `PATCH /api/chats/{id}/side-chats/{threadId}` | Ordinary JSON persistence response |

Use byte-stream relay/backpressure without full-response buffering or JSON/SSE conversion. Preserve content type, cache/no-buffer headers and incremental flush. Handle UTF-8 splits and a terminal sentinel split across packets. Disconnecting a viewer releases that subscription; it must not send an inference abort. Only explicit abort/side-stop endpoints cancel work. A transport error after headers must not be rewritten as a fabricated successful JSON response.

Keep the documented starting policies: 2-second NARU connect timeout, 30-second header deadline only for quick routes, no inappropriate total deadline on turn/global/side streams or long import/conversion work, and a 2-second twin-summary deadline. If you make limits configurable, retain these defaults and test the deployed values. Retry a safe read at most once only when no connection was made; do not retry mutations or started streams. Keep the NARU and twin failure circuits separate.

### Implement the twin bridge exactly

Only `GET /api/naruprof/twin/summary` calls the twin. Build the private path from trusted configuration:

```text
GET {TWIN_URL}/internal/v1/profiles/{NARUPROF_PROFILE_ID}/summary
Authorization: Bearer <VERTX_TO_TWIN_TOKEN>
```

Pass through status, content type and body, especially:

```json
{"profileId":"f7933216-20db-49cb-90e0-3a9d5396966d","sequence":"3","teachingSessions":"1","practiceSessions":"1","propositions":"2","reasoningChains":"1"}
```

```text
404 {"code":"twin_missing"}       confirmed profile tombstone
503 {"code":"twin_unavailable"}   bootstrap/unavailable native Ditto
```

Retain the numeric fields as uint64 decimal **strings**; never coerce to floating-point numbers. If the twin cannot be reached within the 2-second deadline, generate 503 `{"code":"twin_unavailable"}`. Other learning routes must work during this failure. Reject unsupported methods and do not permit a supplied profile ID to change the selected learner.

### Renderer

Ensure server-side reads used by the four page/layout entry points call the facade with `RENDERER_TO_VERTX_TOKEN`, and restrict that credential to the intended reads. The browser talks to Kong using relative URLs, including during reload and navigation. It never talks to NARU/twin or carries the SSR token. Confirm no Next server action or renderer API fallback invokes the old backend. Bind the renderer on this computer's Tailscale IP, port 3000; document the real package launch command and hostname option. Kong will probe `/` unless you explicitly agree on and implement a dedicated renderer health route.

## Ubuntu 24.04 LTS: Tailscale and service binding

Use Bash on the actual Ubuntu 24.04 host. Confirm `VERSION_ID=24.04` in `/etc/os-release`. If Tailscale is already installed, skip installation. Otherwise download the [official Linux installer](https://tailscale.com/docs/install/linux), read it, and run it; these are host commands, not coding-agent sandbox commands:

```bash
curl --fail --show-error --location https://tailscale.com/install.sh --output /tmp/naruprof-tailscale-install.sh
# Inspect /tmp/naruprof-tailscale-install.sh, then:
sh /tmp/naruprof-tailscale-install.sh
sudo systemctl enable --now tailscaled
sudo tailscale up
```

Complete login with your invited identity in the **same team tailnet** as NARU. If already connected, keep that account and configuration. Set only the device name without resetting other preferences, then collect the actual address:

```bash
sudo tailscale set --hostname=vertx-box
tailscale status
VERTX_TS_IP=$(tailscale ip -4)
printf 'Vert.x/renderer host: %s\n' "$VERTX_TS_IP"
```

Have the tailnet administrator assign `tag:naruprof-vertx` using the admin console. The full proposed policy is included below; merge it once with the team's actual identities. Ordinary testers may enter only through Kong. NARU's designated test-runner tag allows direct boundary probes. Do not enable Funnel/Serve, exit-node advertising or subnet routing.

Collect the three actual peer IPv4 addresses and the existing profile UUID from NARU:

```bash
read -rp 'NARU Tailscale IPv4: ' NARU_TS_IP
read -rp 'Kong Tailscale IPv4: ' KONG_TS_IP
read -rp 'Ditto Tailscale IPv4: ' DITTO_TS_IP
read -rp 'Installed NARU profile UUID: ' NARUPROF_PROFILE_ID
export NARUPROF_PROFILE_ID
export VERTX_HOST="$VERTX_TS_IP"
export VERTX_PORT=8081
export VERTX_URL="http://${VERTX_TS_IP}:8081"
export NARU_HTTP_URL="http://${NARU_TS_IP}:8082"
export TWIN_URL="http://${DITTO_TS_IP}:8083"
export LH_DESKTOP_SERVER=false
# IP literals retain the original access policy; list real DNS names too if testers use them.
export LH_ALLOWED_HOSTS='kong-box,REPLACE_WITH_ACTUAL_KONG_FQDN'
# Load these four matching fixture tokens privately into the relevant server processes:
# GATEWAY_TO_VERTX_TOKEN, RENDERER_TO_VERTX_TOKEN,
# VERTX_TO_NARU_TOKEN, VERTX_TO_TWIN_TOKEN
```

Bind the facade on `$VERTX_TS_IP:8081` and Next renderer on `$VERTX_TS_IP:3000`. Adapt the real package script's `--hostname`/`--port` arguments; do not merely set an unused environment variable. Renderer SSR uses `VERTX_URL` and its renderer token; browser URLs remain relative to Kong. For containers the internal listener may use `0.0.0.0`, but publish only the specified host Tailscale address/port pairs.

Check firewall state with `sudo ufw status verbose`. If UFW is active, add narrowly scoped ingress for the Kong computer and the NARU test runner; do not enable/disable UFW or replace unrelated rules. With the variables above populated:

```bash
sudo ufw allow in on tailscale0 from "$KONG_TS_IP" to "$VERTX_TS_IP" port 8081 proto tcp
sudo ufw allow in on tailscale0 from "$KONG_TS_IP" to "$VERTX_TS_IP" port 3000 proto tcp
sudo ufw allow in on tailscale0 from "$NARU_TS_IP" to "$VERTX_TS_IP" port 8081 proto tcp
sudo ufw allow in on tailscale0 from "$NARU_TS_IP" to "$VERTX_TS_IP" port 3000 proto tcp
```

Use `ss -ltnp` to verify both listeners. Probe peer connectivity and HTTP health from this host:

```bash
tailscale ping "$NARU_TS_IP"
curl --fail --max-time 5 "http://${NARU_TS_IP}:8082/internal/health/ready"
curl --max-time 5 "http://${DITTO_TS_IP}:8083/internal/health/ready"
curl --fail --max-time 5 "http://${VERTX_TS_IP}:8081/internal/health/ready"
curl --fail --max-time 15 "http://${VERTX_TS_IP}:3000/"
```

NARU/facade readiness should be 200 once running. Twin readiness may be 503 while initializing. A VPN ping alone does not establish that the TCP service is listening. Give the NARU owner and Kong owner your actual facade URL, renderer URL and MagicDNS name, without publishing tokens.

## Tests and completion evidence

With fixture peers verify every method/path, repeated queries, uploads, exact error statuses and all stream rows above. Cover authentication failures, wrong-role SSR writes, spoofed forwarded headers, valid/invalid browser Origin, desktop capability, twin timeout and concurrent learning. Assert first stream bytes arrive before the upstream completes. Include binary and multipart preservation and downstream cancellation/backpressure tests.

With real peers check anonymous private health, authenticated NARU settings, renderer SSR settings and the public settings response agree. A direct gateway-role probe must include the public context:

```sh
curl -H "Authorization: Bearer ${GATEWAY_TO_VERTX_TOKEN}" \
  -H 'Host: <KONG_TS_IP>:8080' -H 'X-Forwarded-Proto: http' \
  -H 'Origin: http://<KONG_TS_IP>:8080' \
  'http://<VERTX_TS_IP>:8081/api/settings'
```

Regular browser/test calls use Kong without a service token. Compare private/public twin summary at the same revision; allow bounded lag. Stop native Ditto and prove NARU learning still works. Run a renderer page reload to exercise SSR rather than checking API requests alone.

The NARU machine is the designated test runner and needs temporary `tag:naruprof-test-runner` network access to all tested boundaries. Its core command is `python3 endpoints/check_integration.py --live --smoke --grpc --require-twin`. Passing it does not replace full streaming, route-inventory, browser or Electron acceptance. Report actual code changes, tested commands/results, your IP/name and two ports, relevant configuration names, and missing NARU feature blockers to the user. Do not automatically message teammates.

## Appendix A — common wire and testing reference

The single public origin is `http://<KONG_TS_IP>:8080`. For ordinary learning APIs: browser → Kong:8080 → Vert.x:8081 → NARU:8082. The twin summary path instead goes Vert.x → twin:8083. Pages/assets go Kong → renderer:3000; renderer SSR reads go renderer → Vert.x. The twin initiates NARU gRPC:9092; committed state flows back on that Watch connection. Only the twin talks to the native Ditto API. Kong's launcher probes private readiness. The NARU computer has a separate temporary test-runner grant to probe every boundary; a normal tester has only Kong access.

Use one persisted NARU profile UUID and five **distinct** fixture role tokens. Token names indicate their sending/validating peers: GATEWAY_TO_VERTX_TOKEN, RENDERER_TO_VERTX_TOKEN, VERTX_TO_NARU_TOKEN, VERTX_TO_TWIN_TOKEN, TWIN_TO_NARU_TOKEN. Tailscale provides reachability; it does not distribute or replace bearer authentication. Do not put service tokens in the browser or tracked files. The fixture test runner may temporarily hold all five for direct comparisons.

Core payloads to preserve:

```text
POST /api/chats
Content-Type: application/json
{"title":"Fractions"}
→ 200 {"id":"<id>","title":"Fractions"}

POST /api/chat
Content-Type: application/json
{"chatId":"<id>","input":{"type":"text","text":"Why is 1/2 equal to 2/4?"}}
→ ordinary admission: 200 {"ok":true}
→ overlap: 409; missing model configuration: route-specific 503
→ pending-sibling completion can itself be SSE
```

Create practice by adding `"kind":"practice"`; omitted kind is teaching. Chat/side streams and multipart formats are specified in the main requirements. Do not assume every successful endpoint returns JSON or status 200. Preserve domain 400/404/409/412/413/502/503 responses and endpoint-specific bodies; never replace a refusal with a fake success. Side-thread PATCH and global/turn stream semantics differ.

Private Java health paths are exact GET `/internal/health/live` and `/internal/health/ready`, without a role token. NARU's protected `GET /internal/v1/profile/export` is an authenticated ZIP stream, not a public API route. Test Kong control endpoints on its own loopback and native Ditto/operator endpoints under their owner's roles. No public route may expose these private surfaces.

## Appendix B — full application route inventory

Brackets represent one parameter; `[...file]` and `[...segment]` consume remaining path segments. These 46 paths expand to 69 method/path pairs. Document-conversion methods include intentional refusals; forward the method so the owning handler can respond correctly. The additional twin GET below is owned by Vert.x, not NARU.

| Public path | Methods |
| --- | --- |
| `/api/activity/abort` | POST |
| `/api/activity` | GET |
| `/api/chat` | POST |
| `/api/chats/[id]/artifact-ui` | POST |
| `/api/chats/[id]/dismiss` | POST |
| `/api/chats/[id]/images/[snapshotId]` | GET |
| `/api/chats/[id]/markdown` | GET |
| `/api/chats/[id]` | GET, PUT, DELETE |
| `/api/chats/[id]/settings` | PUT |
| `/api/chats/[id]/side-chats/[threadId]` | PATCH, GET |
| `/api/chats/[id]/side-chats/[threadId]/stop` | POST |
| `/api/chats/[id]/side-chats` | GET, POST |
| `/api/chats/[id]/steer` | POST |
| `/api/chats/[id]/stream` | GET |
| `/api/chats` | GET, POST |
| `/api/claude-code` | GET |
| `/api/custom-provider` | GET, POST, PATCH, DELETE |
| `/api/events` | GET |
| `/api/graph/costs` | GET |
| `/api/graph/coverage/extract` | POST |
| `/api/graph/import` | POST |
| `/api/graph/nodes/[id]` | DELETE |
| `/api/graph/positions` | PUT |
| `/api/graph/render-settings` | GET, PUT |
| `/api/graph` | GET |
| `/api/graph/sources` | GET, DELETE, POST |
| `/api/graph/status` | GET |
| `/api/jobs` | GET |
| `/api/keys/[id]` | PUT, DELETE |
| `/api/keys` | GET |
| `/api/models` | GET |
| `/api/plugins/[id]/assets/[...file]` | GET |
| `/api/plugins/[id]/call` | POST |
| `/api/plugins/[id]/documents/markdown` | POST, OPTIONS, GET, HEAD, PUT, PATCH, DELETE |
| `/api/plugins/[id]` | PUT |
| `/api/plugins` | GET, POST |
| `/api/search` | GET |
| `/api/settings/[section]` | PUT |
| `/api/settings/prompts/[...segment]` | PUT, DELETE |
| `/api/settings/prompts` | GET |
| `/api/settings` | GET |
| `/api/stt/token` | GET |
| `/api/subscriptions/browser` | GET, POST |
| `/api/subscriptions` | GET, POST |
| `/api/themes/[id]` | DELETE |
| `/api/themes` | GET, POST |
| `/api/naruprof/twin/summary` | GET (additional Vert.x → twin read) |

Current missing NARU method/path pairs (24; placeholder names normalized):

- `DELETE /api/custom-provider`
- `DELETE /api/plugins/{}/documents/markdown`
- `GET /api/claude-code`
- `GET /api/custom-provider`
- `GET /api/graph/costs`
- `GET /api/plugins`
- `GET /api/plugins/{}/assets/{*}`
- `GET /api/plugins/{}/documents/markdown`
- `GET /api/search`
- `GET /api/subscriptions`
- `GET /api/subscriptions/browser`
- `HEAD /api/plugins/{}/documents/markdown`
- `OPTIONS /api/plugins/{}/documents/markdown`
- `PATCH /api/custom-provider`
- `PATCH /api/plugins/{}/documents/markdown`
- `POST /api/chats/{}/artifact-ui`
- `POST /api/custom-provider`
- `POST /api/plugins`
- `POST /api/plugins/{}/call`
- `POST /api/plugins/{}/documents/markdown`
- `POST /api/subscriptions`
- `POST /api/subscriptions/browser`
- `PUT /api/plugins/{}`
- `PUT /api/plugins/{}/documents/markdown`

These are backend feature blockers. Route-forwarding tests can pass while a feature remains unimplemented. Full acceptance requires the original features and refusal semantics; do not treat an arbitrary 404 as successful feature implementation. The owner already has a core preflight tool, but it does not test the full inventory.

## Appendix C — tailnet administrator policy template

One administrator applies this once after replacing the two example login identities, including the tester identity in the final test case. Merge with the existing tailnet policy; preserve unrelated settings. Remove or scope conflicting allow-all rules for these devices, because access grants are additive. Validate the policy and its included tests in the Tailscale admin console before saving. This is a proposed test topology, not a claim that the policy is already active.

Assign Kong `tag:naruprof-kong`, Ubuntu/renderer `tag:naruprof-vertx`, twin `tag:naruprof-ditto`, and NARU both `tag:naruprof-naru` and temporary `tag:naruprof-test-runner`. The runner tag deliberately broadens the owner's diagnostic access. Ordinary browser testers use their invited untagged devices and receive Kong access only. Network rules restrict ports; per-service bearer checks restrict API roles/paths on those ports.

```json
{
  "groups": {
    "group:naruprof-admins": ["replace-admin@example.com"],
    "group:naruprof-testers": ["replace-tester@example.com"]
  },
  "tagOwners": {
    "tag:naruprof-kong": ["group:naruprof-admins"],
    "tag:naruprof-vertx": ["group:naruprof-admins"],
    "tag:naruprof-naru": ["group:naruprof-admins"],
    "tag:naruprof-ditto": ["group:naruprof-admins"],
    "tag:naruprof-test-runner": ["group:naruprof-admins"]
  },
  "grants": [
    {"src": ["group:naruprof-testers"], "dst": ["tag:naruprof-kong"], "ip": ["tcp:8080"]},
    {"src": ["tag:naruprof-kong"], "dst": ["tag:naruprof-vertx"], "ip": ["tcp:8081", "tcp:3000"]},
    {"src": ["tag:naruprof-kong"], "dst": ["tag:naruprof-naru"], "ip": ["tcp:8082"]},
    {"src": ["tag:naruprof-kong"], "dst": ["tag:naruprof-ditto"], "ip": ["tcp:8083"]},
    {"src": ["tag:naruprof-vertx"], "dst": ["tag:naruprof-vertx"], "ip": ["tcp:8081"]},
    {"src": ["tag:naruprof-vertx"], "dst": ["tag:naruprof-naru"], "ip": ["tcp:8082"]},
    {"src": ["tag:naruprof-vertx"], "dst": ["tag:naruprof-ditto"], "ip": ["tcp:8083"]},
    {"src": ["tag:naruprof-ditto"], "dst": ["tag:naruprof-naru"], "ip": ["tcp:9092"]},
    {"src": ["tag:naruprof-test-runner"], "dst": ["tag:naruprof-kong"], "ip": ["tcp:8080"]},
    {"src": ["tag:naruprof-test-runner"], "dst": ["tag:naruprof-vertx"], "ip": ["tcp:8081", "tcp:3000"]},
    {"src": ["tag:naruprof-test-runner"], "dst": ["tag:naruprof-naru"], "ip": ["tcp:8082", "tcp:9092"]},
    {"src": ["tag:naruprof-test-runner"], "dst": ["tag:naruprof-ditto"], "ip": ["tcp:8083"]}
  ],
  "tests": [
    {"src": "tag:naruprof-kong", "proto": "tcp", "accept": ["tag:naruprof-vertx:8081", "tag:naruprof-vertx:3000", "tag:naruprof-naru:8082", "tag:naruprof-ditto:8083"], "deny": ["tag:naruprof-naru:9092"]},
    {"src": "tag:naruprof-vertx", "proto": "tcp", "accept": ["tag:naruprof-naru:8082", "tag:naruprof-ditto:8083"], "deny": ["tag:naruprof-naru:9092"]},
    {"src": "tag:naruprof-ditto", "proto": "tcp", "accept": ["tag:naruprof-naru:9092"], "deny": ["tag:naruprof-vertx:8081", "tag:naruprof-naru:8082"]},
    {"src": "tag:naruprof-test-runner", "proto": "tcp", "accept": ["tag:naruprof-kong:8080", "tag:naruprof-vertx:8081", "tag:naruprof-vertx:3000", "tag:naruprof-naru:8082", "tag:naruprof-naru:9092", "tag:naruprof-ditto:8083"]},
    {"src": "replace-tester@example.com", "proto": "tcp", "accept": ["tag:naruprof-kong:8080"], "deny": ["tag:naruprof-vertx:8081", "tag:naruprof-naru:8082", "tag:naruprof-naru:9092", "tag:naruprof-ditto:8083"]}
  ]
}
```

Official references: [Tailscale network grants](https://tailscale.com/docs/reference/syntax/grants), [CLI preferences and status](https://tailscale.com/docs/reference/tailscale-cli). Do not enable policy/host changes by replacing examples with guessed identities or addresses.
