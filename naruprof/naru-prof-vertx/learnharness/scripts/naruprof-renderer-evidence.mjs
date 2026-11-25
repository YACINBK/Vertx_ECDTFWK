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
// Phase 5 leftovers: a scripted lesson reaching a plugin question, and a code/math answer.
const LESSON = "LESSON-PLUGIN teach me halving in code";
const CODEBLOCK = "CODEBLOCK-DEMO show halving in code and math";
const TWO_WINDOWS = "TWO-WINDOWS-TURN explain quarters";
const TW_FIRST = "Two quarters make a half. ";
const TW_MIDDLE = "Four quarters make a whole. ";
const TW_LAST = "So a quarter is half of a half.";
const LEARNER_CODE = "function half(n) { return n / 2; }";

/** The scripted lesson, decided from the conversation itself (tools offered, tools already called,
 *  learner answer present): probe_done → (teacher) plan_init → coding_question → feedback. */
function scriptedLesson(body) {
	if (!body.includes(LESSON)) return null;
	let request;
	try { request = JSON.parse(body); } catch { return null; }
	const history = JSON.stringify(request.messages ?? []);
	const offered = new Set((request.tools ?? []).map((tool) => tool?.function?.name));
	const called = (name) => history.includes(`"name":"${name}"`);
	if (offered.has("probe_done")) {
		if (!called("probe_done")) {
			return { tool: "probe_done", args: { assessment: { strands: [{ strand: "halving numbers",
				assessment: "Knows that halving divides by two; has not written it as code yet." }],
			summary: "Ready to express halving as a function." } } };
		}
		return { text: "Thanks, that tells me where to start." };
	}
	if (offered.has("plan_init") && !called("plan_init")) {
		return { tool: "plan_init", args: { mermaid: "graph TD\n  halves[Halving numbers] --> half-function[Halving in code]" } };
	}
	if (offered.has("coding_question") && !called("coding_question")) {
		return { tool: "coding_question", args: {
			type: "check", nodeId: "half-function",
			question: "Write a JavaScript function `half(n)` that returns half of `n`.",
			payload: {
				language: "javascript",
				starterCode: "function half(n) {\n  \n}",
				modelSolution: "```js\nfunction half(n) { return n / 2; }\n```",
				tests: { program: process.execPath, args: ["-"], code: [
					"const fs = require('fs');",
					"const half = new Function(fs.readFileSync('answer.txt', 'utf8') + '; return half;')();",
					"process.exit(half(4) === 2 && half(1) === 0.5 ? 0 : 1);",
				].join("\n") },
			},
		} };
	}
	if (history.includes("return n / 2")) return { text: "Your half function passes the tests. Well done." };
	return { text: "Take your time." };
}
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
	let releaseMiddle;
	let releaseLast;
	const middleGate = new Promise((resolve) => { releaseMiddle = resolve; });
	const lastGate = new Promise((resolve) => { releaseLast = resolve; });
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
			const lesson = scriptedLesson(body);
			if (lesson?.tool) {
				const call = { index: 0, id: `call_${lesson.tool}`, type: "function", function: { name: lesson.tool, arguments: JSON.stringify(lesson.args) } };
				res.write(`data: ${JSON.stringify({ id: "e", object: "chat.completion.chunk", created: 0, model: "fixture-model",
					choices: [{ index: 0, delta: { role: "assistant", tool_calls: [call] }, finish_reason: null }] })}\n\n`);
				res.write(`data: ${JSON.stringify({ id: "e", object: "chat.completion.chunk", created: 0, model: "fixture-model",
					choices: [{ index: 0, delta: {}, finish_reason: "tool_calls" }], usage: { prompt_tokens: 10, completion_tokens: 5, total_tokens: 15 } })}\n\n`);
				res.end("data: [DONE]\n\n");
				return;
			}
			if (lesson?.text) {
				chunk(res, lesson.text, true);
			} else if (body.includes(CODEBLOCK)) {
				chunk(res, "Here is the idea:\n\n```js\nconst half = (n) => n / 2;\nconsole.log(half(4));\n```\n\nIn maths: $\\frac{1}{2} = \\frac{2}{4}$.", true);
			} else if (body.includes(TWO_WINDOWS)) {
				chunk(res, TW_FIRST, true);
				await middleGate;
				chunk(res, TW_MIDDLE, false);
				await lastGate;
				chunk(res, TW_LAST, false);
			} else if (body.includes(MARKER)) {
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
	return { baseUrl: `http://127.0.0.1:${port}/v1`, release, releaseMiddle, releaseLast, close: () => server.close() };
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
		await until("both Electron windows", async () => (await browser.pages()).length >= 2, 30_000);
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
		// ── Phase 5 leftovers: a pending plugin question → reload → submit in its editor → reload ──
		const enabled = await api(origin, "PUT", "/api/plugins/coding-questions", { enabled: true });
		check("the coding-questions plugin is enabled through the facade", enabled.status === 200, { status: enabled.status });
		const lessonChat = (await api(origin, "POST", "/api/chats", { title: "Plugin lesson" })).json();
		await page.goto(`${origin}/chat/${lessonChat.id}`, { waitUntil: "domcontentloaded" });
		await page.waitForFunction(() => document.body.innerText.includes("fixture-model"), { timeout: 30_000 });
		const lessonAdmitted = await api(origin, "POST", "/api/chat", { chatId: lessonChat.id, input: { type: "text", text: LESSON } });
		check("the scripted lesson is admitted (probe → plan → coding question)", lessonAdmitted.status === 200);
		const questionCard = () => [...document.querySelectorAll("button")].some((b) => (b.innerText || "").includes("Check your understanding"));
		await page.waitForFunction(questionCard, { timeout: 60_000 });
		const pendingText = await page.evaluate(() => document.body.innerText);
		check("the window shows the probe assessment, the plan and the pending coding question",
			pendingText.includes("PROBE ASSESSMENT") && pendingText.includes("Halving in code") && pendingText.includes("Write a JavaScript function"));
		await page.screenshot({ path: path.join(OUT, "5-plugin-question-pending.png") });

		await page.reload({ waitUntil: "domcontentloaded" });
		const survived = await page.waitForFunction(questionCard, { timeout: 30_000 }).then(() => true, () => false);
		check("the pending plugin question survives a reload (served through the facade)", survived);

		await page.evaluate(() => [...document.querySelectorAll("button")].find((b) => (b.innerText || "").includes("Check your understanding"))?.click());
		const editor = await page.waitForSelector('[aria-label="Code answer"]', { timeout: 30_000 });
		check("opening the question shows the plugin's code editor and a Submit answer control", Boolean(editor)
			&& await page.evaluate(() => [...document.querySelectorAll("button")].some((b) => (b.innerText || "").trim() === "Submit answer")));
		await editor.click();
		await page.keyboard.down("Control");
		await page.keyboard.press("KeyA");
		await page.keyboard.up("Control");
		// One text insertion (not key by key): the editor auto-closes brackets on typed keys.
		await page.keyboard.sendCharacter(LEARNER_CODE);
		const typed = await page.evaluate(() => document.querySelector('[aria-label="Code answer"]')?.textContent ?? "");
		check("the learner's code is in the plugin editor", typed.includes("return n / 2"), { typed });
		await page.screenshot({ path: path.join(OUT, "6-plugin-answer-typed.png") });
		await page.evaluate(() => [...document.querySelectorAll("button")].find((b) => (b.innerText || "").trim() === "Submit answer")?.click());
		const graded = await page.waitForFunction(() => document.body.innerText.includes("passes the tests. Well done."), { timeout: 60_000 })
			.then(() => true, () => false);
		check("submitting in the window reaches the teacher and its feedback streams in", graded);
		const testsPassed = await page.waitForFunction(() => /tests passed/i.test(document.body.innerText), { timeout: 30_000 })
			.then(() => true, () => false);
		check("the plugin's own test run passed on the learner's code (answered card shows TESTS PASSED)", testsPassed);
		await page.screenshot({ path: path.join(OUT, "7-plugin-answered.png") });

		await page.reload({ waitUntil: "domcontentloaded" });
		await page.waitForFunction(() => document.body.innerText.includes("Well done."), { timeout: 30_000 });
		const afterReload = await page.evaluate(() => ({
			text: document.body.innerText,
			pendingCard: [...document.querySelectorAll("button")].some((b) => (b.innerText || "").includes("Check your understanding")),
		}));
		const feedbackCopies = afterReload.text.split("passes the tests. Well done.").length - 1;
		check("after reload the question is answered (no pending card) and the feedback appears exactly once",
			!afterReload.pendingCard && feedbackCopies === 1, { feedbackCopies, pendingCard: afterReload.pendingCard });
		await page.screenshot({ path: path.join(OUT, "8-plugin-reloaded.png") });

		// ── code block and maths rendering in a streamed answer ──────────────────────────────────
		const codeChat = (await api(origin, "POST", "/api/chats", { title: "Code and maths" })).json();
		await page.goto(`${origin}/chat/${codeChat.id}`, { waitUntil: "domcontentloaded" });
		await page.waitForFunction(() => document.body.innerText.includes("fixture-model"), { timeout: 30_000 });
		await api(origin, "POST", "/api/chat", { chatId: codeChat.id, input: { type: "text", text: CODEBLOCK } });
		await page.waitForFunction(() => [...document.querySelectorAll("pre code, pre")].some((el) => el.textContent.includes("const half")), { timeout: 30_000 });
		await sleep(1500); // let highlighting and KaTeX settle
		const rendered = await page.evaluate(() => {
			const block = [...document.querySelectorAll("pre")].find((el) => el.textContent.includes("const half"));
			return {
				codeBlock: Boolean(block),
				highlightedTokens: block ? block.querySelectorAll("span").length : 0,
				katex: document.querySelectorAll(".katex").length,
				rawFenceVisible: document.body.innerText.includes("```"),
				rawMathVisible: document.body.innerText.includes("\\frac"),
			};
		});
		check("a streamed fenced code block renders as a highlighted code block", rendered.codeBlock && rendered.highlightedTokens > 3 && !rendered.rawFenceVisible, rendered);
		check("streamed maths renders with KaTeX", rendered.katex > 0 && !rendered.rawMathVisible, rendered);
		await page.screenshot({ path: path.join(OUT, "9-code-and-maths.png") });

		// ── the assignment's milestone, rendered: two open windows, one disconnects mid-lesson ──────
		const windowA = page;
		const windowB = (await browser.pages()).find((candidate) => candidate !== page);
		windowB.setDefaultTimeout(30_000);
		const twoChat = (await api(origin, "POST", "/api/chats", { title: "Two windows" })).json();
		const chatUrl = `${origin}/chat/${twoChat.id}`;
		const openSubscribed = async (target) => {
			let subscribed = false;
			const onRequest = (request) => { if (new URL(request.url()).pathname === "/api/events") subscribed = true; };
			target.on("request", onRequest);
			await target.goto(chatUrl, { waitUntil: "domcontentloaded" });
			await target.waitForFunction(() => document.body.innerText.includes("fixture-model"), { timeout: 30_000 });
			await until("a window's event-stream subscription", async () => subscribed, 30_000);
			target.off("request", onRequest);
		};
		const copiesIn = async (target, text) => (await target.evaluate(() => document.body.innerText)).split(text).length - 1;
		await openSubscribed(windowA);
		await openSubscribed(windowB);
		const twoAdmitted = await api(origin, "POST", "/api/chat", { chatId: twoChat.id, input: { type: "text", text: TWO_WINDOWS } });
		check("two windows: the lesson turn is admitted", twoAdmitted.status === 200, { status: twoAdmitted.status });
		const firstInBoth = await Promise.all([windowA, windowB].map((target) =>
			target.waitForFunction((text) => document.body.innerText.includes(text), { timeout: 30_000 }, TW_FIRST.trim()).then(() => true, () => false)));
		check("two windows: both show the first streamed part mid-lesson", firstInBoth.every(Boolean));
		await windowA.screenshot({ path: path.join(OUT, "10-two-windows-A-partial.png") });
		await windowB.screenshot({ path: path.join(OUT, "11-two-windows-B-partial.png") });

		// Window A disconnects (its event and turn streams close) while the lesson keeps streaming.
		await windowA.goto("about:blank");
		model.releaseMiddle();
		const middleInB = await windowB.waitForFunction((text) => document.body.innerText.includes(text), { timeout: 30_000 }, TW_MIDDLE.trim())
			.then(() => true, () => false);
		check("two windows: while A is disconnected, B keeps receiving the lesson", middleInB);

		// Window A reconnects before settlement: it must catch up without duplicating anything.
		await openSubscribed(windowA);
		const caughtUp = await windowA.waitForFunction((text) => document.body.innerText.includes(text), { timeout: 30_000 }, TW_MIDDLE.trim())
			.then(() => true, () => false);
		check("two windows: the reconnected window catches up on the part it missed", caughtUp,
			{ firstCopiesInA: await copiesIn(windowA, TW_FIRST.trim()) });
		model.releaseLast();
		const settledInBoth = await Promise.all([windowA, windowB].map((target) =>
			target.waitForFunction((text) => document.body.innerText.includes(text), { timeout: 30_000 }, TW_LAST).then(() => true, () => false)));
		check("two windows: both show the settled answer", settledInBoth.every(Boolean));
		await sleep(1000); // let any late or replayed frame land before counting
		const counts = {};
		for (const [name, target] of [["A", windowA], ["B", windowB]]) {
			counts[name] = { first: await copiesIn(target, TW_FIRST.trim()), middle: await copiesIn(target, TW_MIDDLE.trim()), last: await copiesIn(target, TW_LAST) };
		}
		check("two windows: each window shows exactly one copy of every part of the settled answer",
			Object.values(counts).every((c) => c.first === 1 && c.middle === 1 && c.last === 1), counts);
		await windowA.screenshot({ path: path.join(OUT, "12-two-windows-A-settled.png") });
		await windowB.screenshot({ path: path.join(OUT, "13-two-windows-B-settled.png") });
		await Promise.all([windowA, windowB].map((target) => target.reload({ waitUntil: "domcontentloaded" })));
		await Promise.all([windowA, windowB].map((target) =>
			target.waitForFunction((text) => document.body.innerText.includes(text), { timeout: 30_000 }, TW_LAST)));
		const reloadCounts = {};
		for (const [name, target] of [["A", windowA], ["B", windowB]]) {
			reloadCounts[name] = { first: await copiesIn(target, TW_FIRST.trim()), last: await copiesIn(target, TW_LAST) };
		}
		check("two windows: after reload both still show exactly one copy",
			Object.values(reloadCounts).every((c) => c.first === 1 && c.last === 1), reloadCounts);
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
