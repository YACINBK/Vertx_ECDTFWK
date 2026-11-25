#!/usr/bin/env node
/**
 * NaruProf live stack: the real LearnHarness frontend, served and fed through Vert.x, left running
 * for interactive use (demos, manual testing). Not a test; nothing is checked or torn down until
 * Ctrl+C.
 *
 *   browser ─▶ public origin  (Kong stand-in: /api → Vert.x with the gateway bearer, rest → renderer)
 *                 ├─ /api/**  ─▶ Vert.x facade (dev profile) ─▶ NARU stand-in (pristine LearnHarness)
 *                 └─ pages    ─▶ NaruProf renderer (.next/standalone) ── SSR reads ─▶ Vert.x
 *
 * Until the real NARU and Kong exist, the original LearnHarness backend plays NARU and a small
 * proxy plays Kong. The renderer and Vert.x are the real deliverables.
 *
 * Usage (from naru-prof-vertx/learnharness, after `npm run build` and `../scripts/reference-peer.sh`):
 *   node scripts/naruprof-live.mjs                  # bring your own model: Settings → models
 *   node scripts/naruprof-live.mjs --fixture-model  # built-in scripted model, no API key needed
 *
 * Environment (optional):
 *   NARUPROF_PUBLIC_HOST  address the public origin listens on (default 127.0.0.1;
 *                         `$(tailscale ip -4)` lets teammates open it over the tailnet)
 *   NARUPROF_PUBLIC_PORT  default 8080      MAVEN_BIN  default mvn (needs JAVA_HOME → JDK 25)
 *   NARUPROF_LIVE_DATA    data directory, kept between runs (default ../.live)
 *   VERTX_PORT, NARU_PORT, RENDERER_PORT, MODEL_PORT   internal ports (default 8081, 8082, 3000, 8090)
 *   *_API_KEY             passed to the NARU stand-in only (never to Vert.x or the renderer)
 */
import { spawn } from "node:child_process";
import * as fs from "node:fs";
import * as http from "node:http";
import * as path from "node:path";

const RENDERER = path.resolve(import.meta.dirname, "..");
const MODULE = path.resolve(RENDERER, "..");
const BASELINE = path.join(MODULE, ".reference", "learnharness", ".next", "standalone");
const RENDERER_SERVER = path.join(RENDERER, ".next", "standalone");
const DATA = path.resolve(process.env.NARUPROF_LIVE_DATA ?? path.join(MODULE, ".live"));
const PUBLIC_HOST = process.env.NARUPROF_PUBLIC_HOST ?? "127.0.0.1";
const PUBLIC_PORT = Number(process.env.NARUPROF_PUBLIC_PORT ?? 8080);
// Contract development defaults (integration-v1.md, "Profile, addresses and trust").
const port = (name, fallback) => Number(process.env[name] ?? fallback);
const PORTS = { vertx: port("VERTX_PORT", 8081), naru: port("NARU_PORT", 8082), renderer: port("RENDERER_PORT", 3000), model: port("MODEL_PORT", 8090) };
const GATEWAY_TOKEN = "dev-gateway-to-vertx"; // dev-profile placeholders, never real credentials
const RENDERER_TOKEN = "dev-renderer-to-vertx";
const FIXTURE_MODEL = process.argv.includes("--fixture-model");

const children = [];
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

function start(name, command, args, options) {
	const log = fs.createWriteStream(path.join(DATA, "logs", `${name}.log`), { flags: "a" });
	const child = spawn(command, args, { ...options, stdio: ["ignore", "pipe", "pipe"], detached: true });
	child.stdout.pipe(log);
	child.stderr.pipe(log);
	child.once("exit", (code, signal) => {
		if (!stopping) {
			console.error(`\n✗ ${name} exited (${signal ?? code}); see ${path.join(DATA, "logs", `${name}.log`)}`);
			shutdown(1);
		}
	});
	children.push(child);
}

async function until(what, probe, timeoutMs = 120_000) {
	process.stdout.write(`  waiting for ${what} … `);
	const deadline = Date.now() + timeoutMs;
	while (Date.now() < deadline) {
		try { if (await probe()) { console.log("ready"); return; } } catch { /* not yet */ }
		await sleep(300);
	}
	throw new Error(`${what} did not become ready in ${timeoutMs / 1000} s`);
}

let stopping = false;
async function shutdown(code = 0) {
	if (stopping) return;
	stopping = true;
	console.log("\nStopping …");
	await Promise.all(children.reverse().map((child) => new Promise((resolve) => {
		if (child.exitCode !== null || child.signalCode !== null) return resolve();
		const kill = (signal) => { try { process.kill(-child.pid, signal); } catch { /* gone */ } };
		const force = setTimeout(() => kill("SIGKILL"), 10_000);
		child.once("exit", () => { clearTimeout(force); resolve(); });
		kill("SIGTERM");
	})));
	process.exit(code);
}
process.on("SIGINT", () => shutdown(0));
process.on("SIGTERM", () => shutdown(0));

/** A tiny OpenAI-compatible model that streams a short tutoring reply word by word, slowly enough
 *  to watch partial answers, reconnects and second windows. */
function startFixtureModel() {
	const server = http.createServer((req, res) => {
		if (req.url.endsWith("/models")) {
			res.writeHead(200, { "content-type": "application/json" });
			return res.end(JSON.stringify({ object: "list", data: [{ id: "fixture-model", object: "model" }] }));
		}
		let body = "";
		req.on("data", (part) => { body += part; });
		req.on("end", async () => {
			let question = "your question";
			try {
				const messages = JSON.parse(body).messages ?? [];
				const last = [...messages].reverse().find((message) => message.role === "user");
				const text = typeof last?.content === "string" ? last.content : last?.content?.find?.((part) => part.type === "text")?.text;
				if (text) question = text.slice(0, 120);
			} catch { /* keep default */ }
			const reply = `(Scripted model, no real AI.) You asked: "${question}". Let's reason it through step by step. `
				+ "First, restate the idea in your own words. Next, try a small example, like 1/2 and 2/4: "
				+ "both shade the same part of a whole. Finally, check: multiplying top and bottom by the same number never changes the value.";
			res.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache" });
			const frame = (delta, finish = null) => res.write(`data: ${JSON.stringify({ id: "live", object: "chat.completion.chunk", created: 0,
				model: "fixture-model", choices: [{ index: 0, delta, finish_reason: finish }] })}\n\n`);
			frame({ role: "assistant", content: "" });
			for (const word of reply.split(/(?<= )/)) {
				if (res.destroyed) return;
				frame({ content: word });
				await sleep(120);
			}
			frame({}, "stop");
			res.end("data: [DONE]\n\n");
		});
	});
	return new Promise((resolve) => server.listen(PORTS.model, "127.0.0.1", () => resolve(server)));
}

/** Kong stand-in: one public origin. Strips caller credentials and forwarding headers, adds the
 *  gateway bearer and a generated X-Forwarded-Proto on /api, keeps Host/Origin/Sec-Fetch-*, never buffers. */
function startPublicOrigin() {
	const server = http.createServer((req, res) => {
		const toApi = req.url === "/api" || req.url.startsWith("/api/") || req.url.startsWith("/api?");
		const headers = { ...req.headers };
		for (const name of Object.keys(headers)) {
			if (name === "authorization" || name.startsWith("x-forwarded-") || name === "forwarded") delete headers[name];
		}
		if (toApi) {
			headers.authorization = `Bearer ${GATEWAY_TOKEN}`;
			headers["x-forwarded-proto"] = "http";
		}
		const upstream = http.request({ host: "127.0.0.1", port: toApi ? PORTS.vertx : PORTS.renderer, method: req.method, path: req.url, headers }, (reply) => {
			res.writeHead(reply.statusCode, reply.headers);
			reply.pipe(res);
		});
		upstream.on("error", () => { if (!res.headersSent) res.writeHead(502); res.end(); });
		res.on("close", () => upstream.destroy());
		req.pipe(upstream);
	});
	return new Promise((resolve, reject) => {
		server.once("error", reject);
		server.listen(PUBLIC_PORT, PUBLIC_HOST, () => resolve(server));
	});
}

async function configureFixtureModel(origin) {
	const send = (method, pathname, body, extra = {}) => fetch(origin + pathname, { method,
		headers: { "content-type": "application/json", origin, "sec-fetch-site": "same-origin", ...extra }, body: JSON.stringify(body) });
	const current = await fetch(origin + "/api/custom-provider");
	const provider = await send("POST", "/api/custom-provider", { baseUrl: `http://127.0.0.1:${PORTS.model}/v1`, authMode: "keyless" },
		{ "if-match": current.headers.get("etag") ?? "*" });
	const slot = { model: { provider: "custom", id: "fixture-model" } };
	const models = await send("PUT", "/api/settings/models", { strong: slot, cheap: slot, vision: slot });
	if (!provider.ok || !models.ok) throw new Error(`fixture model setup failed (provider ${provider.status}, models ${models.status})`);
}

async function main() {
	for (const [what, file, fix] of [["NARU stand-in (reference LearnHarness)", BASELINE, "../scripts/reference-peer.sh"],
		["renderer", RENDERER_SERVER, "npm run build"]]) {
		if (!fs.existsSync(path.join(file, "server.js"))) throw new Error(`${what} not built: run ${fix}`);
	}
	fs.mkdirSync(path.join(DATA, "logs"), { recursive: true });
	fs.mkdirSync(path.join(DATA, "naru-data"), { recursive: true });
	fs.mkdirSync(path.join(DATA, "renderer-legacy"), { recursive: true });
	// Standalone needs its static files beside it (what scripts/build-server.mjs copies for packaging).
	fs.cpSync(path.join(RENDERER, ".next", "static"), path.join(RENDERER_SERVER, ".next", "static"), { recursive: true });
	fs.cpSync(path.join(RENDERER, "public"), path.join(RENDERER_SERVER, "public"), { recursive: true });

	const clean = Object.fromEntries(Object.entries(process.env).filter(([name]) => !name.startsWith("LH_") && !name.endsWith("_API_KEY")));
	const keys = Object.fromEntries(Object.entries(process.env).filter(([name]) => name.endsWith("_API_KEY")));

	console.log(`NaruProf live stack — data and logs in ${DATA}`);
	if (FIXTURE_MODEL) await startFixtureModel();
	start("naru-standin", process.execPath, ["server.js"], { cwd: BASELINE, env: { ...clean, ...keys, PORT: String(PORTS.naru), HOSTNAME: "127.0.0.1",
		NODE_ENV: "production", NEXT_TELEMETRY_DISABLED: "1", LH_DATA_DIR: path.join(DATA, "naru-data"), LH_AUTH_FILE: path.join(DATA, "naru-auth.json") } });
	start("vertx", process.env.MAVEN_BIN ?? "mvn", ["-o", "-q", "spring-boot:run", "-Dspring-boot.run.profiles=dev"], { cwd: MODULE, env: { ...clean,
		VERTX_PORT: String(PORTS.vertx), NARU_HTTP_URL: `http://127.0.0.1:${PORTS.naru}`,
		...(process.env.LH_ALLOWED_HOSTS ? { LH_ALLOWED_HOSTS: process.env.LH_ALLOWED_HOSTS } : {}) } });
	start("renderer", process.execPath, ["server.js"], { cwd: RENDERER_SERVER, env: { ...clean, PORT: String(PORTS.renderer), HOSTNAME: "127.0.0.1",
		NODE_ENV: "production", NEXT_TELEMETRY_DISABLED: "1", VERTX_URL: `http://127.0.0.1:${PORTS.vertx}`, RENDERER_TO_VERTX_TOKEN: RENDERER_TOKEN,
		LH_DATA_DIR: path.join(DATA, "renderer-legacy"), LH_AUTH_FILE: path.join(DATA, "renderer-legacy", "auth.json") } });

	await until("NARU stand-in", async () => (await fetch(`http://127.0.0.1:${PORTS.naru}/api/settings`)).ok);
	await until("Vert.x", async () => (await fetch(`http://127.0.0.1:${PORTS.vertx}/internal/health/ready`)).ok);
	await until("renderer", async () => (await fetch(`http://127.0.0.1:${PORTS.renderer}/chat/new`)).status < 500);
	await startPublicOrigin();
	const local = `http://127.0.0.1:${PUBLIC_PORT}`;
	await until("public origin", async () => (await fetch(`${local}/api/settings`)).ok, 15_000);
	if (FIXTURE_MODEL) {
		await configureFixtureModel(local);
		console.log("  scripted model configured (Settings shows provider \"custom\", model \"fixture-model\")");
	}

	console.log(`\n✓ Open  http://${PUBLIC_HOST}:${PUBLIC_PORT}/`);
	console.log(`  Vert.x :${PORTS.vertx}   renderer :${PORTS.renderer}   NARU stand-in :${PORTS.naru}   (internal, loopback only)`);
	if (!FIXTURE_MODEL) console.log("  No model yet? Open Settings and connect a provider, or restart with --fixture-model.");
	console.log("  Ctrl+C stops everything.\n");
}

main().catch((error) => {
	console.error(`\n✗ ${error.message}`);
	shutdown(1);
});
