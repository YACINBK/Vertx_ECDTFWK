"use strict";
/**
 * TEST FIXTURE (Phase 6): a stand-in for Kong's integrated launcher, used only by
 * scripts/naruprof-desktop-e2e.mjs. It implements the drop-in interface Electron uses
 * (electron/launcher.cjs) and records what Electron did to it as JSON lines in
 * NARUPROF_STUB_REPORT:
 *   - serves the public origin on 127.0.0.1:$PORT: a page, and /api/settings + /api/themes that
 *     require the per-launch desktop capability (x-learnharness-desktop == LH_DESKTOP_API_SECRET);
 *   - becomes ready after NARUPROF_STUB_READY_MS; NARUPROF_STUB_MODE=crash exits 3 at once;
 *   - keeps a launch counter in LH_DATA_DIR (upgrade/temp-profile persistence);
 *   - performs a read-only "snapshot" round trip over the inherited sign-in IPC channel;
 *   - records SIGTERM and exits cleanly.
 */
const fs = require("node:fs");
const http = require("node:http");
const path = require("node:path");

const report = (entry) => fs.appendFileSync(process.env.NARUPROF_STUB_REPORT, JSON.stringify({ t: Date.now(), ...entry }) + "\n");
const secret = process.env.LH_DESKTOP_API_SECRET ?? "";
const dataDir = process.env.LH_DATA_DIR;

fs.mkdirSync(dataDir, { recursive: true });
const counterFile = path.join(dataDir, "stub-launches.json");
let launches = 0;
try { launches = JSON.parse(fs.readFileSync(counterFile, "utf8")).launches; } catch { /* first launch */ }
launches += 1;
fs.writeFileSync(counterFile, JSON.stringify({ launches }));

report({
	event: "start", pid: process.pid, launches,
	env: {
		PORT: process.env.PORT, HOSTNAME: process.env.HOSTNAME, LH_DATA_DIR: dataDir, LH_AUTH_FILE: process.env.LH_AUTH_FILE,
		LH_DESKTOP_SERVER: process.env.LH_DESKTOP_SERVER, secretIsHex64: /^[0-9a-f]{64}$/.test(secret),
		secretFingerprint: require("node:crypto").createHash("sha256").update(secret).digest("hex").slice(0, 12),
		NARUPROF_DESKTOP_BINARY: process.env.NARUPROF_DESKTOP_BINARY, ELECTRON_RUN_AS_NODE: process.env.ELECTRON_RUN_AS_NODE,
	},
	ipc: typeof process.send === "function",
});

if (process.env.NARUPROF_STUB_MODE === "crash") {
	report({ event: "crash" });
	process.exit(3);
}

const readyAt = Date.now() + Number(process.env.NARUPROF_STUB_READY_MS ?? 1500);
let readyReported = false;
const page = `<!doctype html><title>loading</title><body>stub
<script>
fetch("/api/settings").then(async (r) => {
  await fetch("/probe");
  document.title = "settings:" + r.status;
});
</script>`;

const server = http.createServer((request, response) => {
	const supplied = request.headers["x-learnharness-desktop"];
	const capability = supplied === undefined ? "none" : supplied === secret ? "valid" : "invalid";
	report({ event: "request", method: request.method, path: request.url, capability, dest: request.headers["sec-fetch-dest"] ?? "none" });
	if (Date.now() < readyAt) {
		response.writeHead(503).end("starting");
		return;
	}
	if (!readyReported) {
		readyReported = true;
		report({ event: "ready" });
	}
	if (request.url === "/") return response.writeHead(200, { "content-type": "text/html" }).end(page);
	if (request.url === "/probe") return response.writeHead(200).end("ok");
	if (request.url.startsWith("/api/")) {
		if (capability !== "valid") return response.writeHead(403, { "content-type": "application/json" }).end('{"error":"capability"}');
		if (request.url === "/api/settings") {
			return response.writeHead(200, { "content-type": "application/json" })
				.end(JSON.stringify({ settings: { appearance: { theme: "ivory" }, general: { autoUpdate: true } } }));
		}
		if (request.url === "/api/themes") return response.writeHead(200, { "content-type": "application/json" }).end('{"themes":[]}');
	}
	response.writeHead(404).end();
});
server.listen(Number(process.env.PORT), process.env.HOSTNAME);

// The inherited sign-in IPC channel: one read-only snapshot round trip.
if (process.send) {
	process.on("message", (message) => {
		if (message?.channel === "lh:subscriptions" && message.id === "stub-probe") report({ event: "ipc-reply", ok: message.ok === true });
	});
	setTimeout(() => process.send({ channel: "lh:subscriptions", id: "stub-probe", op: "snapshot" }), 200);
}

process.on("SIGTERM", () => {
	report({ event: "stop", signal: "SIGTERM" });
	server.close();
	setTimeout(() => process.exit(0), 50);
});
