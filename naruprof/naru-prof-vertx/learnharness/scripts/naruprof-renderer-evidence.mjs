#!/usr/bin/env node
/**
 * NaruProf Phase 5 evidence: the adapted renderer, running with its legacy data directory
 * UNREADABLE, renders and streams entirely through the Vert.x facade.
 *
 *   browser (Electron/Puppeteer) ─▶ single origin (Kong stand-in, test only)
 *        ├─ /api/**  ─▶ Vert.x facade (dev profile)  ─▶ NARU stand-in (pristine LearnHarness baseline)
 *        └─ pages    ─▶ NaruProf renderer (this checkout's .next/standalone)        ─▶ scripted model
 *
 * Usage (from naru-prof-vertx/learnharness, after `npm run build` here and
 * `scripts/reference-peer.sh` in the module):
 *   JAVA_HOME=… MAVEN_BIN=… xvfb-run -a node scripts/naruprof-renderer-evidence.mjs [outDir]
 * Writes evidence.json and screenshots to outDir (default ../evidence/phase5).
 */
import { spawn } from "node:child_process";
import * as fs from "node:fs";
import * as http from "node:http";
import * as net from "node:net";
import * as os from "node:os";
import * as path from "node:path";
import puppeteer from "puppeteer-core";

const RENDERER = path.resolve(import.meta.dirname, "..");
const MODULE = path.resolve(RENDERER, "..");
const BASELINE = path.join(MODULE, ".reference", "learnharness", ".next", "standalone");
const OUT = path.resolve(process.argv[2] ?? path.join(MODULE, "evidence", "phase5"));
const GATEWAY_TOKEN = "dev-gateway-to-vertx";
const RENDERER_TOKEN = "dev-renderer-to-vertx";
const MARKER = "EVIDENCE-TURN why is one half two quarters";
const children = [];
let home; // temp home for this run; always removed at the end
const evidence = { startedAt: new Date().toISOString(), checks: [] };

function check(name, ok, detail = {}) {
	evidence.checks.push({ name, ok: Boolean(ok), ...detail });
	console.log(`${ok ? "PASS" : "FAIL"}  ${name}`);
}

const freePort = () => new Promise((resolve, reject) => {
	const server = net.createServer();
	server.listen(0, "127.0.0.1", () => { const { port } = server.address(); server.close(() => resolve(port)); });
	server.on("error", reject);
});

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

async function until(what, predicate, timeoutMs = 60_000) {
	const deadline = Date.now() + timeoutMs;
	for (;;) {
		try { if (await predicate()) return; } catch { /* not yet */ }
		if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
		await sleep(200);
	}
}

function start(name, command, args, options) {
	const log = fs.createWriteStream(path.join(OUT, `${name}.log`));
	const child = spawn(command, args, { ...options, stdio: ["ignore", "pipe", "pipe"], detached: true });
	child.stdout.pipe(log);
	child.stderr.pipe(log);
	children.push(child);
	return child;
}

/** Stops every service (whole process groups) and waits for them to exit; SIGKILL after 10 s. */
async function stopAll() {
	await Promise.all(children.reverse().map((child) => new Promise((resolve) => {
		if (child.exitCode !== null || child.signalCode !== null) return resolve();
		const kill = (signal) => { try { process.kill(-child.pid, signal); } catch { /* already gone */ } };
		const force = setTimeout(() => kill("SIGKILL"), 10_000);
		child.once("exit", () => { clearTimeout(force); resolve(); });
		kill("SIGTERM");
	})));
}

// ── scripted OpenAI-compatible model: the evidence turn streams, then holds at a gate ───────────
async function startModel() {
	let release;
	const gate = new Promise((resolve) => { release = resolve; });
	const port = await freePort();
	const chunk = (res, content, first) => res.write(`data: ${JSON.stringify({ id: "e", object: "chat.completion.chunk", created: 0, model: "fixture-model",
		choices: [{ index: 0, delta: first ? { role: "assistant", content } : { content }, finish_reason: null }] })}\n\n`);
	const finish = (res) => {
		res.write(`data: ${JSON.stringify({ id: "e", object: "chat.completion.chunk", created: 0, model: "fixture-model",
			choices: [{ index: 0, delta: {}, finish_reason: "stop" }], usage: { prompt_tokens: 10, completion_tokens: 5, total_tokens: 15 } })}\n\n`);
		res.end("data: [DONE]\n\n");
	};
	const server = http.createServer((req, res) => {
		let body = "";
		req.on("data", (part) => { body += part; });
		req.on("end", async () => {
			if (req.method === "GET" && req.url === "/v1/models") {
				res.writeHead(200, { "content-type": "application/json" });
				res.end(JSON.stringify({ object: "list", data: [{ id: "fixture-model", object: "model" }] }));
				return;
			}
			res.writeHead(200, { "content-type": "text/event-stream" });
			if (body.includes(MARKER)) {
				chunk(res, "Halving both ", true);
				await gate;
				chunk(res, "parts keeps the ratio.", false);
			} else {
				chunk(res, "ok", true);
			}
			finish(res);
		});
	});
	await new Promise((resolve) => server.listen(port, "127.0.0.1", resolve));
	return { baseUrl: `http://127.0.0.1:${port}/v1`, release, close: () => server.close() };
}

// ── Kong stand-in: one origin, /api → Vert.x with the gateway credential, the rest → renderer ──
async function startSingleOrigin(vertxPort, rendererPort) {
	const port = await freePort();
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
		const upstream = http.request({ host: "127.0.0.1", port: toApi ? vertxPort : rendererPort, method: req.method, path: req.url, headers }, (reply) => {
			res.writeHead(reply.statusCode, reply.headers);
			reply.pipe(res);
		});
		upstream.on("error", () => { if (!res.headersSent) res.writeHead(502); res.end(); });
		res.on("close", () => upstream.destroy());
		req.pipe(upstream);
	});
	await new Promise((resolve) => server.listen(port, "127.0.0.1", resolve));
	return { origin: `http://127.0.0.1:${port}`, close: () => server.close() };
}

async function api(origin, method, pathname, body, extra = {}) {
	const response = await fetch(origin + pathname, {
		method,
		headers: { ...(body === undefined ? {} : { "content-type": "application/json" }), origin, "sec-fetch-site": "same-origin", ...extra },
		body: body === undefined ? undefined : JSON.stringify(body),
	});
	const text = await response.text();
	return { status: response.status, headers: response.headers, text, json: () => JSON.parse(text) };
}

async function main() {
	fs.mkdirSync(OUT, { recursive: true });
	if (!fs.existsSync(path.join(BASELINE, "server.js"))) throw new Error("baseline not built: run scripts/reference-peer.sh");
	const rendererServer = path.join(RENDERER, ".next", "standalone");
	if (!fs.existsSync(path.join(rendererServer, "server.js"))) throw new Error("renderer not built: run npm run build");
	// Standalone needs its static files beside it (what scripts/build-server.mjs copies for packaging).
	fs.cpSync(path.join(RENDERER, ".next", "static"), path.join(rendererServer, ".next", "static"), { recursive: true });
	fs.cpSync(path.join(RENDERER, "public"), path.join(rendererServer, "public"), { recursive: true });

	home = fs.mkdtempSync(path.join(os.tmpdir(), "naruprof-evidence-"));
	const legacy = path.join(home, "legacy-renderer-data");
	fs.mkdirSync(legacy);
	fs.chmodSync(legacy, 0o000); // the renderer's legacy store is inaccessible for the whole run
	evidence.legacyDataDir = { mode: "000" };

	const model = await startModel();
	const naruPort = await freePort();
	const vertxPort = await freePort();
	const rendererPort = await freePort();
	const baseEnv = Object.fromEntries(Object.entries(process.env).filter(([name]) => !name.startsWith("LH_") && !name.endsWith("_API_KEY")));

	fs.mkdirSync(path.join(home, "naru-data"));
	start("naru-standin", process.execPath, ["server.js"], { cwd: BASELINE, env: { ...baseEnv, PORT: String(naruPort), HOSTNAME: "127.0.0.1", NODE_ENV: "production",
		LH_DATA_DIR: path.join(home, "naru-data"), LH_AUTH_FILE: path.join(home, "naru-auth.json"), LH_IGNORE_ENV_KEYS: "1", NEXT_TELEMETRY_DISABLED: "1" } });
	const maven = process.env.MAVEN_BIN ?? "mvn";
	start("vertx", maven, ["-o", "-q", "spring-boot:run", "-Dspring-boot.run.profiles=dev"], { cwd: MODULE, env: { ...baseEnv,
		VERTX_PORT: String(vertxPort), NARU_HTTP_URL: `http://127.0.0.1:${naruPort}` } });
	start("renderer", process.execPath, ["server.js"], { cwd: rendererServer, env: { ...baseEnv, PORT: String(rendererPort), HOSTNAME: "127.0.0.1",
		NODE_ENV: "production", NEXT_TELEMETRY_DISABLED: "1", VERTX_URL: `http://127.0.0.1:${vertxPort}`, RENDERER_TO_VERTX_TOKEN: RENDERER_TOKEN,
		LH_DATA_DIR: legacy, LH_AUTH_FILE: path.join(legacy, "auth.json") } });

	await until("NARU stand-in", async () => (await fetch(`http://127.0.0.1:${naruPort}/api/settings`)).ok);
	await until("Vert.x readiness", async () => (await fetch(`http://127.0.0.1:${vertxPort}/internal/health/ready`)).ok, 120_000);
	await until("renderer", async () => (await fetch(`http://127.0.0.1:${rendererPort}/chat/new`)).status < 500);
	const single = await startSingleOrigin(vertxPort, rendererPort);
	const origin = single.origin;
	evidence.ports = { naru: naruPort, vertx: vertxPort, renderer: rendererPort, origin };

	// ── configure through the single origin, exactly as the browser UI would ──────────────────────
	const current = await api(origin, "GET", "/api/custom-provider");
	const connected = await api(origin, "POST", "/api/custom-provider", { baseUrl: model.baseUrl, authMode: "keyless" }, { "if-match": current.headers.get("etag") });
	const slot = { model: { provider: "custom", id: "fixture-model" } };
	const models = await api(origin, "PUT", "/api/settings/models", { strong: slot, cheap: slot, vision: slot });
	check("model configured through the single origin", connected.status === 200 && models.status === 200);

	const themes = (await api(origin, "GET", "/api/themes")).json().themes;
	const dark = themes.find((theme) => theme.builtin !== false && theme.mode === "dark" && theme.id !== "default") ?? themes.find((theme) => theme.mode === "dark");
	const appearance = (await api(origin, "GET", "/api/settings")).json().settings?.appearance ?? {};
	const themed = await api(origin, "PUT", "/api/settings/appearance", { ...appearance, theme: dark.id });
	check(`appearance set to the dark theme "${dark.id}"`, themed.status === 200, { status: themed.status });
	const chat = (await api(origin, "POST", "/api/chats", { title: "Evidence lesson" })).json();

	// ── HTTP evidence: server-rendered first paint and direct navigation, via the facade ─────────
	const home200 = await fetch(origin + "/");
	const homeHtml = await home200.text();
	const htmlTag = homeHtml.match(/<html[^>]*>/)?.[0] ?? "";
	check("home SSR 200 with the dark theme class on <html> (first paint)", home200.status === 200 && /class="[^"]*\bdark\b/.test(htmlTag), { htmlTag: htmlTag.slice(0, 300) });
	check("home SSR carries theme CSS variables inline (no wrong first frame)", /style="[^"]*--/.test(htmlTag));
	const direct = await fetch(`${origin}/chat/${chat.id}`);
	const directHtml = await direct.text();
	check("direct navigation to /chat/{id} renders via the facade", direct.status === 200 && directHtml.includes("Evidence lesson"), { status: direct.status });
	const missing = await fetch(`${origin}/chat/chat_0_0`);
	check("direct navigation to an unknown chat is a 404", missing.status === 404, { status: missing.status });
	const rendererApi = await fetch(`http://127.0.0.1:${rendererPort}/api/settings`);
	check("the renderer itself refuses /api (no legacy handler runs)", rendererApi.status === 404, { status: rendererApi.status, body: (await rendererApi.text()).slice(0, 120) });

	// ── before/after: the original monolith renders its own pages (the NARU stand-in) vs the
	//    NaruProf renderer reading through Vert.x. Server render time to full HTML, 20 runs each.
	async function timings(base, pathname) {
		const samples = [];
		for (let run = 0; run < 20; run++) {
			const started = performance.now();
			const response = await fetch(base + pathname);
			await response.text();
			if (response.status !== 200) throw new Error(`${base}${pathname} answered ${response.status}`);
			samples.push(performance.now() - started);
		}
		samples.sort((a, b) => a - b);
		return { medianMs: +samples[10].toFixed(1), p95Ms: +samples[18].toFixed(1) };
	}
	const before = `http://127.0.0.1:${naruPort}`;
	evidence.renderTimings = {
		note: "before = original monolith (reads its own store); after = NaruProf renderer via the Vert.x facade through the single origin; same machine, same data",
		home: { before: await timings(before, "/"), after: await timings(origin, "/") },
		chatDirectNavigation: { before: await timings(before, `/chat/${chat.id}`), after: await timings(origin, `/chat/${chat.id}`) },
	};
	console.log("render timings", JSON.stringify(evidence.renderTimings));

	// ── browser evidence (Electron's Chromium driven by Puppeteer) ───────────────────────────────
	const electron = path.join(RENDERER, "node_modules", "electron", "dist", "electron");
	const browser = await puppeteer.launch({
		executablePath: electron,
		args: ["--no-sandbox", path.join(RENDERER, "scripts", "naruprof-evidence-electron.cjs")],
		headless: false,
		defaultViewport: null,
		protocolTimeout: 60_000,
	});
	try {
		await until("Electron window", async () => (await browser.pages()).length > 0, 30_000);
		const page = (await browser.pages())[0];
		page.setDefaultTimeout(30_000);
		// Like a real window, the page must be hydrated and subscribed to the window event stream
		// before a turn starts, or it cannot hear "turn-started" (the source client behaves the same).
		let eventsRequested = false;
		page.on("request", (request) => { if (new URL(request.url()).pathname === "/api/events") eventsRequested = true; });
		await page.goto(`${origin}/chat/${chat.id}`, { waitUntil: "domcontentloaded" });
		const firstPaint = await page.evaluate(() => ({
			htmlClass: document.documentElement.className,
			background: getComputedStyle(document.body).backgroundColor,
		}));
		check("browser first paint uses the dark theme class", /\bdark\b/.test(firstPaint.htmlClass), firstPaint);
		await page.screenshot({ path: path.join(OUT, "1-first-paint.png") });

		await page.waitForFunction(() => document.body.innerText.includes("fixture-model"), { timeout: 30_000 });
		await until("the window event-stream subscription", async () => eventsRequested, 30_000);
		evidence.subscribedBeforeAdmission = eventsRequested;
		const admitted = await api(origin, "POST", "/api/chat", { chatId: chat.id, input: { type: "text", text: MARKER } });
		check("turn admitted through the facade", admitted.status === 200, { status: admitted.status });
		await page.waitForFunction(() => document.body.innerText.includes("Halving both"), { timeout: 30_000 });
		const before = await page.evaluate(() => document.body.innerText.includes("parts keeps the ratio."));
		check("the open window shows the first streamed frame before completion", !before);
		await page.screenshot({ path: path.join(OUT, "2-partial-before-completion.png") });

		model.release();
		await page.waitForFunction(() => document.body.innerText.includes("parts keeps the ratio."), { timeout: 30_000 });
		check("the open window shows the settled answer", true);
		await page.screenshot({ path: path.join(OUT, "3-settled.png") });

		await page.reload({ waitUntil: "domcontentloaded" });
		const reloaded = await page.evaluate(() => document.body.innerText);
		const copies = reloaded.split("parts keeps the ratio.").length - 1;
		check("reload (direct navigation) shows exactly one copy of the settled answer", copies === 1, { copies });
		// After hydration the client's own reads (through the facade) fill the session controls.
		const hydrated = await page.waitForFunction(() => document.body.innerText.includes("fixture-model"), { timeout: 15_000 })
			.then(() => true, () => false);
		check("after hydration the reloaded window shows the configured model", hydrated);
		await page.screenshot({ path: path.join(OUT, "4-reloaded.png") });
	} finally {
		await browser.close().catch(() => {});
	}

	fs.chmodSync(legacy, 0o700);
	const legacyEntries = fs.readdirSync(legacy);
	check("the renderer never wrote to its legacy data directory", legacyEntries.length === 0, { entries: legacyEntries });
	single.close();
	model.close();
}

let failed = false;
try {
	await main();
	failed = evidence.checks.some((entry) => !entry.ok);
} catch (error) {
	failed = true;
	evidence.error = String(error?.stack ?? error);
	console.error(error);
} finally {
	await stopAll();
	if (home) {
		try {
			fs.chmodSync(path.join(home, "legacy-renderer-data"), 0o700);
		} catch { /* not created */ }
		fs.rmSync(home, { recursive: true, force: true });
	}
	evidence.finishedAt = new Date().toISOString();
	evidence.passed = !failed;
	fs.writeFileSync(path.join(OUT, "evidence.json"), JSON.stringify(evidence, null, "\t") + "\n");
	console.log(`${failed ? "FAILED" : "ALL CHECKS PASSED"}; evidence in ${OUT}`);
	process.exit(failed ? 1 : 0);
}
