# Integration over Tailscale

How the four NaruProf modules (NARU, Vert.x, Kong, Eclipse Ditto) reach each other during
integration (Phase 7) when each team runs its real service on its own machine. The team agreed to
use Tailscale. This guide explains what Tailscale does for us and what it does not do. It also
covers the settings each module needs and how to check that the setup works.

Ground truth stays `implementation-prompts/contracts/integration-v1.md`. **Using Tailscale changes
no contract.** It changes only the addresses in the contract's address table, and the contract
already makes those configurable: "Each module supplies a standalone start command and an
integrated command that accepts the settings above." The Vert.x module needs **no code change**
for this. Only environment variables change (§5).

---

## 1. What Tailscale does here

The contract was written for one machine. Every address in its table is `127.0.0.1`:

| Logical setting | Contract default | Owner |
|---|---|---|
| Public origin | `http://127.0.0.1:8080` | Kong |
| `RENDERER_URL` | `http://127.0.0.1:3000` | Vert.x team (renderer) |
| `VERTX_URL` | `http://127.0.0.1:8081` | Vert.x |
| `NARU_HTTP_URL` | `http://127.0.0.1:8082` | NARU |
| `NARU_GRPC_TARGET` | `127.0.0.1:9092` | NARU |
| `TWIN_URL` | `http://127.0.0.1:8083` | Ditto module (twin facade) |
| `DITTO_API_BASE` | private Ditto origin + `/api/2` | Ditto module |

For integration, each team keeps its service on its own machine, so `127.0.0.1` stops working
across teams. Those machines may sit on different home networks, behind NAT, or on campus Wi-Fi.
Tailscale gives them one **private network (a "tailnet")**:

1. **Reachability.** Every machine gets a stable private address (`100.x.y.z`) and a name
   (MagicDNS, for example `naru-box.<tailnet>.ts.net`). Machines reach each other by that address
   wherever they are, with no router port forwarding and no public IP. The contract's "private
   endpoints" become tailnet addresses.
2. **Privacy.** Tailnet traffic is end-to-end encrypted with WireGuard. A service that listens
   only on its tailnet address cannot be reached from the internet or the local Wi-Fi. This is
   what lets us keep the contract's "private Servlet", "private gRPC" and "private management
   surface" promises across machines.
3. **Network-level least privilege.** The tailnet access policy (ACLs, §4) can allow exactly the
   calls the contract defines, such as Kong → Vert.x and Vert.x → NARU, and drop everything else.
4. **Name resolution.** MagicDNS fills the role of the contract's "Container profiles use private
   service DNS" when there is no container network to provide it.

In Pyramid terms, Tailscale is the **transport under the remote clients**. The Pyramid guide
(`pyramid/pyramid-architecture/pyramid-architecture.md`) says: "In each consumer assembly, bind
that facade to its remote client". Vert.x's `NaruHttpClient` and `TwinHttpClient` already are
those remote clients (DAL side of our pyramid). The tailnet address goes into their configuration,
the assembly layer is unchanged, and the Convergence Rule is unaffected.

## 2. What Tailscale does NOT do

These limits matter because getting them wrong would quietly weaken what the contract requires.

| Tailscale does not... | So we still... |
|---|---|
| **Authenticate service roles.** A tailnet identity names a *machine* or a person, not a role such as "the gateway" or "the renderer". | Keep the contract's per-role bearer tokens on every hop (`GATEWAY_TO_VERTX_TOKEN`, `RENDERER_TO_VERTX_TOKEN`, `VERTX_TO_NARU_TOKEN`, `VERTX_TO_TWIN_TOKEN`, `TWIN_TO_NARU_TOKEN`). The ACL is defence in depth, **not** a replacement. Vert.x answers 401 without a valid bearer, tailnet or not. |
| **Replace Kong as the public origin.** | Send every browser request through Kong. Testers open Kong's address, never Vert.x, NARU or the renderer directly. |
| **Become part of the product.** | Ship the desktop app with everything on loopback, started by Kong's launcher on one machine. Nothing in any module may depend on Tailscale. It is the integration-testing network only. |
| **Make HTTP into HTTPS.** WireGuard encrypts the bytes, but the URLs stay `http://`. | Keep service URLs `http://`. Vert.x's NARU and twin clients accept only `http` URLs, as the contract's table does. Browser-side HTTPS is a separate question (§6.3). |
| **Distribute secrets.** | Share fixture tokens out of band (§7), never through ACL files, git or chat logs. |

**Never use Tailscale Funnel.** It publishes a port to the public internet, which breaks the
contract's privacy rules. **Do not put Tailscale Serve in front of Kong** either (§6.3).

## 3. Topology

One machine per team. The names below are suggestions; agree on the real ones (§8).

```
                    tester browser (any tailnet member in group:naruprof-testers)
                                 │  http://kong-box:8080   (public origin)
                                 ▼
   ┌────────────── kong-box ──────────────┐
   │ Kong :8080 (public origin)            │
   │ launcher / harness (readiness probes) │
   └──────┬─────────────────┬──────────────┘
          │ /api, /api/…    │ pages, assets, /_next
          ▼                 ▼
   ┌────────────── vertx-box ─────────────────────────┐
   │ Vert.x facade :8081      Next renderer :3000      │
   │        ▲   renderer SSR reads (RENDERER token) ───┘
   └───┬────┴────────────────────────┬─────────────────┘
       │ VERTX_TO_NARU               │ VERTX_TO_TWIN
       ▼                             ▼
   ┌──── naru-box ─────┐       ┌──────── ditto-box ─────────────┐
   │ NARU HTTP :8082   │◄──────│ twin facade :8083              │
   │ NARU gRPC :9092   │ gRPC  │ Eclipse Ditto /api/2 (local)   │
   └───────────────────┘ TWIN_TO_NARU └─────────────────────────┘
```

Allowed flows (and nothing else):

| # | From | To | Port | Credential | Notes |
|---|---|---|---|---|---|
| 1 | testers | kong-box | 8080 | — (public) | Browser entry. |
| 2 | kong-box | vertx-box | 8081 | `GATEWAY_TO_VERTX_TOKEN` | `/api`, `/api/…`; streams unbuffered (`docs/kong-handoff.md` §3). |
| 3 | kong-box | vertx-box | 3000 | — | Renderer pages and assets. |
| 4 | vertx-box (renderer) | vertx-box (Vert.x) | 8081 | `RENDERER_TO_VERTX_TOKEN` | Same machine; uses the tailnet address because Vert.x listens only there (§5). |
| 5 | vertx-box | naru-box | 8082 | `VERTX_TO_NARU_TOKEN` | Every application route. |
| 6 | vertx-box | ditto-box | 8083 | `VERTX_TO_TWIN_TOKEN` | `GET /internal/v1/profiles/{id}/summary`. |
| 7 | ditto-box | naru-box | 9092 | `TWIN_TO_NARU_TOKEN` (gRPC `authorization` metadata) | Projection snapshot / watch. |
| 8 | kong-box | all three | 8081, 8082, 8083 (+3000) | — | Launcher readiness probes `GET /internal/health/ready` (contract: "Kong's launcher checks the upstream readiness privately"). |

Ditto's native `/api/2` stays **local to ditto-box**. Only the twin facade on the same machine
uses it. If the Ditto team splits Ditto onto another machine, add one row for that hop.

## 4. Tailnet access policy (ACL)

The tailnet admin applies a policy like this one (HuJSON, Tailscale admin console → Access
controls). It uses **tags** for the four service machines and a **group** for the people who
test in the browser. Tagged devices are not tied to a person, and their node keys do not expire
by default, so a machine will not drop off the tailnet in the middle of a test run.

```jsonc
{
  "groups": {
    "group:naruprof-admins":  ["admin@example.com"],          // who may tag machines
    "group:naruprof-testers": ["tester1@example.com", "tester2@example.com"]
  },
  "tagOwners": {
    "tag:naruprof-kong":  ["group:naruprof-admins"],
    "tag:naruprof-vertx": ["group:naruprof-admins"],
    "tag:naruprof-naru":  ["group:naruprof-admins"],
    "tag:naruprof-ditto": ["group:naruprof-admins"]
  },
  "acls": [
    // 1. browser entry: Kong's public origin only
    {"action": "accept", "src": ["group:naruprof-testers"], "dst": ["tag:naruprof-kong:8080"]},
    // 2, 3, 8. Kong → Vert.x facade + renderer, and readiness probes
    {"action": "accept", "src": ["tag:naruprof-kong"],
     "dst": ["tag:naruprof-vertx:8081,3000", "tag:naruprof-naru:8082", "tag:naruprof-ditto:8083"]},
    // 4, 5, 6. renderer → Vert.x (same machine), Vert.x → NARU and twin facade
    {"action": "accept", "src": ["tag:naruprof-vertx"],
     "dst": ["tag:naruprof-vertx:8081", "tag:naruprof-naru:8082", "tag:naruprof-ditto:8083"]},
    // 7. twin → NARU projection
    {"action": "accept", "src": ["tag:naruprof-ditto"], "dst": ["tag:naruprof-naru:9092"]}
  ],
  "tests": [
    {"src": "tag:naruprof-kong",  "accept": ["tag:naruprof-vertx:8081"], "deny": ["tag:naruprof-naru:9092"]},
    {"src": "tag:naruprof-vertx", "accept": ["tag:naruprof-naru:8082", "tag:naruprof-ditto:8083"],
                                  "deny":   ["tag:naruprof-naru:9092", "tag:naruprof-kong:8080"]},
    {"src": "tag:naruprof-ditto", "accept": ["tag:naruprof-naru:9092"], "deny": ["tag:naruprof-vertx:8081"]},
    {"src": "tester1@example.com", "accept": ["tag:naruprof-kong:8080"],
                                   "deny":   ["tag:naruprof-vertx:8081", "tag:naruprof-naru:8082"]}
  ]
}
```

Notes:
- The `tests` block makes Tailscale reject any later policy edit that would open a forbidden
  flow, for example a tester reaching Vert.x directly.
- If the tailnet already has a default "allow all" rule, the rules above restrict nothing.
  Remove it, or scope it away from the `tag:naruprof-*` machines.
- Row 8 lets Kong's machine reach NARU and the twin facade on their *application* ports, because
  the contract puts health on the same services. The bearer tokens still stop Kong from using
  them: Kong holds no NARU or twin token. A separate management port would tighten this (§8).
- An ACL drop shows up as a **timeout**, not as "connection refused". See §9.
- The `@example.com` entries are placeholders. Each team fills in its own logins.

## 5. Per-module settings

General rules for every module:

1. **Listen on the tailnet address, never on `0.0.0.0`.** `0.0.0.0` would also expose the service
   on the machine's Wi-Fi or LAN. Get the address with `tailscale ip -4`. Start `tailscaled`
   before the service so the address exists when the service binds to it.
2. **Point at peers by MagicDNS name** (`http://naru-box.<tailnet>.ts.net:8082`). If a JVM or
   container does not use the system resolver, use the peer's `100.x` address instead. It is
   stable for the life of the node.
3. **Use fixture credentials only.** The contract says "Run using only fixture credentials".

### Vert.x (vertx-box), our module

```bash
# address of this machine on the tailnet
export VERTX_HOST="$(tailscale ip -4)"          # was 127.0.0.1
export VERTX_PORT=8081

# peers
export NARU_HTTP_URL="http://naru-box.<tailnet>.ts.net:8082"
export TWIN_URL="http://ditto-box.<tailnet>.ts.net:8083"

# identity + fixture credentials (see §7 for how they are shared)
export NARUPROF_PROFILE_ID="<the shared profile UUID>"
export GATEWAY_TO_VERTX_TOKEN=...  RENDERER_TO_VERTX_TOKEN=...
export VERTX_TO_NARU_TOKEN=...     VERTX_TO_TWIN_TOKEN=...

# public browser policy (browser mode, not desktop)
export LH_DESKTOP_SERVER=false
export LH_ALLOWED_HOSTS="kong-box,kong-box.<tailnet>.ts.net"   # see below

cd naru-prof-vertx && mvn spring-boot:run      # integrated profile: fails closed if anything is missing
```

**Why `LH_ALLOWED_HOSTS` is needed.** Kong preserves the browser's original `Host`. Vert.x then
applies the original LearnHarness host check (`PublicAccessPolicy.hostAllowed`). It always admits
`localhost` and IP literals, so `http://100.x.y.z:8080` passes. Any **name**, such as `kong-box`
or `kong-box.<tailnet>.ts.net`, must be listed. Otherwise every request through Kong gets a 403
with "This host name is not allowed…". List every spelling a tester might type.

**Renderer (also on vertx-box).** Start it with
`VERTX_URL=http://$(tailscale ip -4):8081` and its `RENDERER_TO_VERTX_TOKEN`. `127.0.0.1` does
not work, because Vert.x no longer listens there. The renderer itself must listen on the tailnet
address, port 3000, for Kong.

### Kong (kong-box)

- Public listener on the tailnet address, port 8080 (or on loopback plus the tailnet address, if
  testers also browse on the Kong machine itself).
- Upstreams: `VERTX_URL=http://vertx-box.<tailnet>.ts.net:8081` and
  `RENDERER_URL=http://vertx-box.<tailnet>.ts.net:3000`.
- Everything in `docs/kong-handoff.md` §2 to §4 still applies: strip the external
  `Authorization`, set the gateway bearer, preserve `Host`, generate `X-Forwarded-Proto` (`http`
  here), and never buffer or retry streams.
- Readiness probes go to each service's tailnet address under `/internal/health/ready`.
  `/internal/**` must still never be routed from the public listener.

### NARU (naru-box)

- HTTP `:8082` and gRPC `:9092` on the tailnet address.
- Accepts `VERTX_TO_NARU_TOKEN` on HTTP and `TWIN_TO_NARU_TOKEN` on gRPC.
- Sees the same preserved `Host` and `Origin` that Kong forwarded, so its own origin comparisons
  work as on one machine. If NARU also applies a host allowlist, it needs the same names as
  `LH_ALLOWED_HOSTS` above. That depends on the parked question "does NARU repeat the access
  checks" (PLAN.md §5).

### Ditto module (ditto-box)

- Twin facade `:8083` on the tailnet address.
- `NARU_GRPC_TARGET=naru-box.<tailnet>.ts.net:9092`.
- Eclipse Ditto (`/api/2`) stays on loopback on ditto-box.

## 6. Effects on behaviour

### 6.1 Latency and our timeouts

All timings in `docs/kong-handoff.md` were measured on loopback. Over the tailnet every hop adds
network latency. A **direct** connection is usually a few milliseconds on the same network. A
**relayed** (DERP) connection can add tens to hundreds of milliseconds. Check with
`tailscale ping <peer>`, which reports `via <ip:port>` for direct and `via DERP(...)` for relayed.

What the Vert.x limits mean on the tailnet:

| Limit (Vert.x) | Value | Over the tailnet |
|---|---|---|
| NARU connect timeout | 2 s | Comfortable, even when relayed. A timeout here means the peer is down, the address is wrong or the ACL drops the call (§9). |
| NARU header deadline (quick routes only) | 30 s | Unaffected. Streams and long routes have no deadline. |
| Twin summary deadline | 2 s | Fine when direct. On a slow relayed path, watch for spurious `twin_unavailable`. |
| NARU retry | GET/HEAD once, only if no connection could be made | Covers a brief tailnet hiccup on reads. Never retries mutations or streams. |
| NARU breaker | 5 consecutive transport failures → 5 s open | A tailnet outage to naru-box gives fast `503 naru_unavailable` instead of piling up requests. |

Leave the limits as they are. If relayed paths cause trouble, fix the connectivity first, for
example by allowing UDP 41641 on the firewall. The limits are configured under
`naruprof.vertx.peers.*` if the team ever decides otherwise.

### 6.2 Streaming

WireGuard forwards packets and does not buffer. SSE, NDJSON and streamed uploads behave as on
loopback, and backpressure still travels end to end. Disconnect semantics hold: a reset from
NARU after headers still reaches the browser as a reset.

### 6.3 Browser origin, HTTP vs HTTPS

Testers open `http://kong-box:8080`, or the FQDN or `100.x` address. Points to know:

- **Origin check on writes.** Vert.x rebuilds the addressed origin from `Host` and Kong's
  `X-Forwarded-Proto`, then compares it with the browser's `Origin`. With plain HTTP through Kong
  this matches, and writes work.
- **Do not put Tailscale Serve (HTTPS) in front of Kong.** The browser would send
  `Origin: https://kong-box.<tailnet>.ts.net`. Kong would receive plain HTTP from Serve and
  generate `X-Forwarded-Proto: http`. Every write would then get 403 "Cross-site requests…". It
  also adds a proxy that Kong's own rules do not control.
- **Secure context.** Browsers treat `http://<name>` (anything but localhost) as *not* a secure
  context, so some browser APIs (clipboard write, `crypto.subtle`, service workers) are disabled.
  Check early whether any LearnHarness flow needs them. If one does, the options are: a tester
  browses on kong-box itself (`http://localhost:8080`), or **Kong** terminates TLS with a
  certificate from `tailscale cert kong-box.<tailnet>.ts.net` and generates
  `X-Forwarded-Proto: https`. That second option is Kong's decision (§8).

### 6.4 Desktop mode

The desktop app (Electron, `LH_DESKTOP_SERVER=1`, per-launch `LH_DESKTOP_API_SECRET`) is
**single-machine by design**. Electron starts Kong's launcher locally and talks to loopback. The
desktop scenarios run on one machine with all four services local, exactly as in production.
Tailscale is for the browser-mode, cross-team scenarios. Do not try to point a desktop window at
a remote Kong. The desktop capability secret is per launch and must not leave the machine.

## 7. Secrets and identity across machines

On one machine the contract has Kong's launcher generate per-launch tokens and hand each one only
to "the named peers". Across four machines there is no single launcher, so:

- **Generate the fixture tokens once per test session** (`openssl rand -hex 32`, 64 characters
  each) and share them through the team's password manager or another end-to-end encrypted
  channel. Never use git, the ACL file, issue trackers or chat history. Every token must be
  different: Vert.x refuses to start if the gateway and renderer tokens are equal.
- **Give each machine only its own tokens:**

  | Token | kong-box | vertx-box | naru-box | ditto-box |
  |---|---|---|---|---|
  | `GATEWAY_TO_VERTX_TOKEN` | sends | checks | — | — |
  | `RENDERER_TO_VERTX_TOKEN` | — | renderer sends, Vert.x checks | — | — |
  | `VERTX_TO_NARU_TOKEN` | — | sends | checks | — |
  | `VERTX_TO_TWIN_TOKEN` | — | sends | — | checks |
  | `TWIN_TO_NARU_TOKEN` | — | — | checks | sends |

- **One `NARUPROF_PROFILE_ID` for the whole run.** NARU provisions the profile and its UUID. The
  NARU team shares the UUID, and Vert.x and the Ditto module set it. It is not a secret, but a
  mismatch makes the twin answer 404 or 503.
- Rotate the tokens after every session and whenever a machine leaves the tailnet.
- No token goes into URLs, logs, SSE or twins (contract). Vert.x already redacts its logs
  (`LogRedactionTest`).

## 8. Decisions the team still has to make

These are integration questions. They do not change the contract, and they should be recorded in
PLAN.md §5 once agreed.

1. Machine names, the tailnet to use, and **who administers the ACL** (tag owner).
2. **Who is in `group:naruprof-testers`**, and whether testers browse remotely or only on
   kong-box.
3. **HTTP or Kong-terminated HTTPS** for the public origin (§6.3). This depends on whether any
   flow needs a secure context.
4. Whether NARU and the Ditto module serve `/internal/health/**` on a **separate management
   port**, so the ACL can give Kong probe-only access (§4, row 8).
5. **Where the renderer runs.** It runs on vertx-box in this guide, since the Vert.x team owns it.
6. How fixture tokens are shared and rotated (§7).
7. Whether Kong's integrated launcher gets a "remote peers" mode (addresses supplied rather than
   started), or each team starts its own service by hand during cross-machine runs.

## 9. Bring-up checklist and troubleshooting

On every machine:

```bash
tailscale up --hostname=<kong-box|vertx-box|naru-box|ditto-box> --advertise-tags=tag:naruprof-<role>
tailscale status                 # all four machines listed
tailscale ip -4                  # this machine's 100.x address
tailscale ping <peer>            # 'via <ip:port>' = direct, 'via DERP' = relayed
```

Then, layer by layer (example from vertx-box; tokens from the environment):

```bash
# 1. Vert.x is up on the tailnet address
curl -s http://$(tailscale ip -4):8081/internal/health/ready            # {"status":"ready"}

# 2. Vert.x → NARU reachable (from vertx-box)
curl -s -o /dev/null -w '%{http_code}\n' http://naru-box.<tailnet>.ts.net:8082/internal/health/ready

# 3. Vert.x → twin facade reachable
curl -s -o /dev/null -w '%{http_code}\n' http://ditto-box.<tailnet>.ts.net:8083/internal/health/ready

# 4. Full path through Kong, as a tester (from a tester machine)
curl -s -H 'Host: kong-box' http://kong-box:8080/api/settings
curl -s http://kong-box:8080/api/naruprof/twin/summary
```

| Symptom | Likely cause | Fix |
|---|---|---|
| `curl` hangs, then times out | ACL drops the flow, or the service is bound elsewhere | Check §4 rules and `tests`; `tailscale ping` the peer. |
| `Connection refused` on the tailnet address | Service still listens on `127.0.0.1` | Set the host to `$(tailscale ip -4)` and restart. |
| `Could not resolve host` | MagicDNS off, or the JVM/container uses another resolver | Enable MagicDNS, or use the `100.x` address. |
| Every `/api` call → **401** | Kong does not send the gateway bearer, or the tokens differ | Re-share the token (§7); check that Kong strips and sets `Authorization`. |
| **403** "This host name is not allowed…" | Tester used a name missing from `LH_ALLOWED_HOSTS` | Add every spelling (short and FQDN) on vertx-box. |
| **403** "Cross-site requests…" on writes only | `Origin` scheme/host ≠ `Host` + `X-Forwarded-Proto` (often Tailscale Serve or a TLS mismatch) | Remove Serve; make Kong's `X-Forwarded-Proto` match what the browser used. |
| **503** `naru_unavailable` | naru-box unreachable, or breaker open after 5 transport failures | Fix connectivity; the breaker probes again after 5 s. |
| **503** `twin_unavailable` while learning works | Twin facade or Ditto down, still bootstrapping, or a slow relayed path | Expected degradation per contract; check ditto-box readiness and `tailscale ping`. |
| Streams arrive in bursts | Kong buffering, not the tailnet | Kong streaming settings (`docs/kong-handoff.md` §3). |
| A machine vanished mid-run | User-owned node whose key expired | Use tagged nodes (§4) or disable key expiry for those machines. |

Once all four checks pass, run the integrated acceptance scenario owned by Kong's harness
(contract, "Integrated acceptance") over the tailnet.
