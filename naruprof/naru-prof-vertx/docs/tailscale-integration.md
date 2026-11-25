# Integration over Tailscale

**Authority: [`INTEGRATION-VERTX.md`](INTEGRATION-VERTX.md)**, the final handoff confirmed with the
team (2026-11-25). That file holds the configuration. This guide explains *why* it looks the way it
does and *how* the Vert.x computer runs it. If the two ever disagree, the handoff wins and this
guide gets fixed.

---

## 1. What Tailscale does here

The integration contract was written for one machine, so every address in its table is
`127.0.0.1`. For the team run, each module runs on its owner's computer:

| Computer | Runs | Tag | Ports |
|---|---|---|---|
| NARU owner (Linux) | NARU, plus the designated **test runner** | `tag:naruprof-naru`, `tag:naruprof-test-runner` | 8082 HTTP, 9092 gRPC |
| **Ours (Ubuntu 24.04 LTS)** | **Vert.x facade + renderer** | `tag:naruprof-vertx` | **8081**, **3000** |
| Kong owner (Windows) | Kong, the public origin | `tag:naruprof-kong` | 8080 |
| Twin owner (Windows) | twin facade + native Ditto | `tag:naruprof-ditto` | 8083 (Ditto `/api/2` stays local) |

Tailscale joins these four computers into one private network (a tailnet):

1. **Reachability.** Each computer gets a stable `100.x.y.z` address, reachable from any network
   without port forwarding. Those addresses replace `127.0.0.1` in the contract's table. The
   contract already makes the table configurable, so no contract changes.
2. **Privacy.** Traffic is end-to-end encrypted (WireGuard). A service bound only to its tailnet
   address cannot be reached from the internet or the local Wi-Fi.
3. **Network least privilege.** The tailnet policy (handoff Appendix C, `grants`) opens exactly
   the calls the contract defines and nothing else.

In Pyramid terms, Tailscale is the transport under our remote clients (`NaruHttpClient`,
`TwinHttpClient`). Only their configured addresses change, and the assembly is unchanged.

## 2. What Tailscale does NOT do

- **It does not authenticate roles.** A tailnet identity names a computer or a person, not "the
  gateway" or "the renderer". Every hop still carries its role bearer token, and Vert.x answers
  401 without one. The handoff puts it this way: "Network rules restrict ports; per-service bearer
  checks restrict API roles/paths on those ports."
- **It does not replace Kong.** Testers enter only through `http://<KONG_TS_IP>:8080`.
- **It is not part of the product.** The shipped desktop app stays on one machine, on loopback.
  Tailscale is for the team run only.
- **It does not turn the URLs into HTTPS.** Service URLs stay `http://`. Our peer clients accept
  only `http`.
- **It does not distribute secrets.** Tokens are shared privately (§5).

The handoff forbids **Funnel, Serve, exit-node advertising and subnet routing**. Serve in front of
Kong would also break the cross-site check on writes: the browser's `https` Origin would not match
Kong's generated `X-Forwarded-Proto: http`.

## 3. Who calls whom

```
 tester browser ──► Kong :8080 (public origin) ──► /api, /api/…  ──► Vert.x :8081 ──► NARU :8082
                                               └─► pages, assets ──► renderer :3000
                         renderer SSR reads (renderer token) ──► Vert.x :8081
                         twin summary only:                       Vert.x :8081 ──► twin :8083
                         twin ──► NARU gRPC :9092 (Watch); only the twin talks to native Ditto
 Kong's launcher ──► private readiness (Vert.x 8081, NARU 8082, twin 8083; renderer probed at "/")
 test runner (NARU computer) ──► every boundary, temporarily
```

| From | To | Port | Credential |
|---|---|---|---|
| testers | Kong | 8080 | none (public) |
| Kong | Vert.x | 8081 | `GATEWAY_TO_VERTX_TOKEN` |
| Kong | renderer | 3000 | none (pages) |
| renderer (our computer) | Vert.x (our computer) | 8081 | `RENDERER_TO_VERTX_TOKEN` (3 reads only) |
| Vert.x | NARU | 8082 | `VERTX_TO_NARU_TOKEN` |
| Vert.x | twin | 8083 | `VERTX_TO_TWIN_TOKEN` |
| twin | NARU | 9092 | `TWIN_TO_NARU_TOKEN` (gRPC metadata) |
| Kong | Vert.x, NARU, twin | 8081, 8082, 8083 | none (`/internal/health/*` only) |
| test runner | all of the above | 8080, 8081, 3000, 8082, 9092, 8083 | may hold all five tokens |

The policy itself, with its built-in tests, is **handoff Appendix C**. One administrator applies
it once, with the team's real identities.

## 4. The Vert.x computer: settings the handoff fixes

| Setting | Value |
|---|---|
| `VERTX_HOST`, `VERTX_PORT` | our Tailscale IPv4 (`tailscale ip -4`), `8081`. Never `0.0.0.0`. |
| `NARU_HTTP_URL` | `http://<NARU_TS_IP>:8082` (not 9090) |
| `TWIN_URL` | `http://<DITTO_TS_IP>:8083` (the twin facade, not Ditto `/api/2`) |
| `VERTX_URL` (renderer) | `http://<VERTX_TS_IP>:8081`. `127.0.0.1` fails because Vert.x listens only on the tailnet address. |
| renderer bind | `<VERTX_TS_IP>:3000` via `npm run start:integrated` (`HOSTNAME`, `PORT`) |
| `NARUPROF_PROFILE_ID` | the UUID NARU already installed (the twin uses the same one) |
| `LH_DESKTOP_SERVER` | `false` (browser mode) |
| `LH_ALLOWED_HOSTS` | the Kong names testers type. IP literals already pass. |
| four tokens | `GATEWAY_TO_VERTX_TOKEN`, `RENDERER_TO_VERTX_TOKEN`, `VERTX_TO_NARU_TOKEN`, `VERTX_TO_TWIN_TOKEN` |

**Why `LH_ALLOWED_HOSTS`.** Kong preserves the browser's `Host`, and Vert.x applies the original
LearnHarness host check. `localhost` and IP literals always pass. Names (`kong-box`, a MagicDNS
FQDN) must be listed, or the answer is 403 "This host name is not allowed…".

**NARU does not repeat the browser checks** (handoff). Vert.x is the only place where Host,
Origin, Sec-Fetch-Site and the desktop capability are enforced, after Kong's bearer has been
verified.

## 5. Running it on our computer

### Once

```bash
# Tailscale (skip the install if present). Host commands: run them yourself, they need sudo.
grep VERSION_ID /etc/os-release                      # 24.04
curl --fail --show-error --location https://tailscale.com/install.sh --output /tmp/naruprof-tailscale-install.sh
less /tmp/naruprof-tailscale-install.sh              # read it
sh /tmp/naruprof-tailscale-install.sh
sudo systemctl enable --now tailscaled
sudo tailscale up                                    # log in with the invited identity, SAME tailnet as NARU
sudo tailscale set --hostname=vertx-box
tailscale status && tailscale ip -4                  # send this address to the NARU and Kong owners

# Builds (from naruprof/naru-prof-vertx)
(cd learnharness && npm run build)
```

Ask the tailnet administrator to tag this computer `tag:naruprof-vertx`.

**Private settings file** (`~/.config/naruprof/team.env`, `chmod 600`, never committed). Fill it
with the real values from the team:

```bash
NARU_TS_IP=100.x.x.x
KONG_TS_IP=100.x.x.x
DITTO_TS_IP=100.x.x.x
NARUPROF_PROFILE_ID=<installed NARU profile UUID>
LH_ALLOWED_HOSTS=kong-box,<actual Kong FQDN if testers use it>
GATEWAY_TO_VERTX_TOKEN=...
RENDERER_TO_VERTX_TOKEN=...
VERTX_TO_NARU_TOKEN=...
VERTX_TO_TWIN_TOKEN=...
```

**Firewall.** Run `sudo ufw status verbose`. If UFW is active, add only these rules. Do not
enable or disable UFW, and do not touch unrelated rules:

```bash
sudo ufw allow in on tailscale0 from "$KONG_TS_IP" to "$VERTX_TS_IP" port 8081 proto tcp
sudo ufw allow in on tailscale0 from "$KONG_TS_IP" to "$VERTX_TS_IP" port 3000 proto tcp
sudo ufw allow in on tailscale0 from "$NARU_TS_IP" to "$VERTX_TS_IP" port 8081 proto tcp
sudo ufw allow in on tailscale0 from "$NARU_TS_IP" to "$VERTX_TS_IP" port 3000 proto tcp
```

### Each run

```bash
export JAVA_HOME=/home/yacin/.local/opt/jdk-25
export PATH="$JAVA_HOME/bin:/home/yacin/.local/opt/apache-maven-3.9.11/bin:/home/yacin/.nvm/versions/node/v26.13.1/bin:$PATH"
scripts/naruprof-team-run.sh start     # Vert.x (integrated profile) + renderer on the tailnet address
scripts/naruprof-team-run.sh check     # in a second terminal: the handoff's probes
```

`start` derives every handoff setting from the four addresses. It fails closed when anything is
missing, and stops both services on Ctrl+C. `check` covers:

- the network: `tailscale ping` to NARU, and both of our listeners;
- private health without a token: NARU, the twin (a 503 while it initializes is reported, not
  failed), the facade, and the renderer `/`;
- settings agreement: NARU read with our NARU token, the facade read as Kong (with the public
  Host, Origin and scheme), and the facade read as the renderer. All three must be identical;
- refusals: 401 without a token, 403 for a renderer write, 403 for a cross-site write;
- the twin: the private summary against the public summary, where the statuses must match and
  bounded lag in the revision is allowed;
- through Kong: `/api/settings`, the renderer page, and `/internal` blocked.

Give the NARU and Kong owners our facade URL `http://<VERTX_TS_IP>:8081`, the renderer URL
`http://<VERTX_TS_IP>:3000` and our MagicDNS name. **Never send tokens with them.**

## 6. Behaviour over the tailnet

- **Latency.** All of our measured timings (`docs/kong-handoff.md`) are on loopback. Over the
  tailnet, `tailscale ping` reports either `via <ip:port>` (direct, a few ms) or `via DERP`
  (relayed, tens to hundreds of ms). The handoff keeps our starting policies:
  - 2 s NARU connect;
  - a 30 s header deadline, on quick routes only;
  - no total deadline on streams, imports or conversion;
  - 2 s for the twin summary;
  - a single retry, for safe reads only, and only when no connection was made;
  - separate NARU and twin circuits.
- **Streaming.** WireGuard does not buffer, so SSE and NDJSON keep their incremental flush and
  backpressure. Closing a viewer releases only its subscription and never aborts inference.
- **Desktop mode** stays single-machine. Do not point a desktop window at a remote Kong.

### 6.4 Secure context over plain HTTP (found in the first team run, 2026-11-25)

Browsers expose some APIs only on HTTPS or `localhost`. LearnHarness uses `crypto.randomUUID()` to
give every new message an ID, so on `http://<KONG_TS_IP>:8080` the send throws before
`POST /api/chat` and the page stays on "Thinking…". The copy-to-clipboard button has the same limit.
The original app always ran on `localhost`, so it never met this.

**For testing (no code change):** each tester marks the Kong origin as secure once in a
Chromium-based browser:

1. Open `chrome://flags/#unsafely-treat-insecure-origin-as-secure` (Edge: `edge://flags/…`,
   Brave: `brave://flags/…`).
2. Enter `http://<KONG_TS_IP>:8080`, set the entry to **Enabled**, then click **Relaunch**.
3. Check in the developer console: `isSecureContext` should print `true`.
4. In Brave, if requests still fail, turn Shields off for that address.

Firefox has no such setting.

**Lasting fix (team decision):** Kong terminates HTTPS with a Tailscale certificate
(`tailscale cert kong-box.<tailnet>.ts.net`) and sends `X-Forwarded-Proto: https`. Testers then open
`https://kong-box.<tailnet>.ts.net:8080`, and that name joins `LH_ALLOWED_HOSTS`. This changes the
handoff's agreed `http://` origin.

## 7. What is still open

- **NARU feature blockers.** NARU implements 45 of the 69 application method/path pairs (handoff
  Appendix B). `BlockedNaruRoutesTest` proves that Vert.x relays all 24 missing pairs and passes
  NARU's own refusal back unchanged. The features themselves stay blocked until NARU builds them.
- **Real identities and addresses.** The policy's placeholder logins, the four computers' IPs, the
  profile UUID and the fixture tokens come from the team on the day of the run.
- The handoff's other acceptance items need the team and the real peers:
  - full streaming;
  - the whole route inventory;
  - browser and Electron acceptance;
  - stopping Ditto while learning continues;
  - the test runner's `python3 endpoints/check_integration.py --live --smoke --grpc --require-twin`.

## 8. Troubleshooting

| Symptom | Likely cause | Fix |
|---|---|---|
| `curl` hangs, then times out | tailnet policy or UFW drops the flow | Check Appendix C grants and the UFW rules in §5. |
| `Connection refused` on the tailnet address | service still bound to `127.0.0.1` | Use `scripts/naruprof-team-run.sh start`. It binds both services to `tailscale ip -4`. |
| Every `/api` call → 401 | gateway token missing or different from Kong's | Re-check `team.env` against Kong's value. |
| 403 "This host name is not allowed…" | tester typed a name not in `LH_ALLOWED_HOSTS` | Add every spelling the testers use. |
| 403 "Cross-site requests…" on writes | Origin ≠ Host + `X-Forwarded-Proto` (Serve, TLS mismatch) | Remove Serve; Kong's scheme must match the browser's. |
| 503 `naru_unavailable` | NARU unreachable, or its circuit is open | Fix connectivity. The circuit probes again after 5 s. |
| 503 `twin_unavailable`, learning works | twin initializing, Ditto down, or the 2 s deadline missed on a relayed path | Expected degradation. Check twin readiness and `tailscale ping`. |
| Renderer pages 500, API fine | renderer cannot reach `VERTX_URL` | Must be the tailnet address, not `127.0.0.1`. |
| Message stays on "Thinking…" and the composer shows `crypto.randomUUID is not a function` | `http://<KONG_TS_IP>:8080` is not a secure context, so the browser hides `crypto.randomUUID` and the message is never sent | For testing, mark the origin as secure in the tester's browser (§6.4). Lasting fix: Kong-terminated HTTPS (team decision). |
| Page shows "This page couldn't load" (React error #441) | a server render failed because Vert.x answered 503: NARU was restarting, or its circuit was open | Keep NARU running; the page recovers on reload once NARU answers. |
| Answer comes back empty, or quiz options read "Option A/B/C/D" | NARU's model context is too small (usage near 4096 tokens), so the prompt and tool examples are cut | NARU side: raise the model context (e.g. Ollama `num_ctx` ≥ 16384) or use a stronger model. |
