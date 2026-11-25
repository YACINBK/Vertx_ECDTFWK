#!/usr/bin/env node
/**
 * NaruProf Phase 6 desktop end-to-end: the REAL electron/main.cjs starting and supervising a
 * stub launcher (scripts/naruprof-stub-launcher.cjs) through the drop-in interface.
 *
 *   xvfb-run -a node scripts/naruprof-desktop-e2e.mjs [outDir]     (default ../evidence/phase6)
 *
 * Electron runs with --no-sandbox ONLY in this harness (its setuid sandbox helper is not
 * installed for this checkout); it loads nothing but the stub's loopback origin.
 */
import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import puppeteer from "puppeteer-core";

const ROOT = path.resolve(import.meta.dirname, "..");
const MODULE = path.resolve(ROOT, "..");
const OUT = path.resolve(process.argv[2] ?? path.join(MODULE, "evidence", "phase6"));
const ELECTRON = path.join(ROOT, "node_modules", "electron", "dist", "electron");
const MAIN = path.join(ROOT, "electron", "main.cjs");
const STUB = path.join(ROOT, "scripts", "naruprof-stub-launcher.cjs");
const evidence = { startedAt: new Date().toISOString(), checks: [] };
const cleanup = [];

function check(name, ok, detail = {}) {
	evidence.checks.push({ name, ok: Boolean(ok), ...detail });
	console.log(`${ok ? "PASS" : "FAIL"}  ${name}`);
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
async function until(what, predicate, timeoutMs = 30_000) {
	const deadline = Date.now() + timeoutMs;
	for (;;) {
		try { const value = await predicate(); if (value) return value; } catch { /* not yet */ }
		if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
		await sleep(100);
	}
}

const readReport = (file) => fs.existsSync(file)
	? fs.readFileSync(file, "utf8").trim().split("\n").filter(Boolean).map((line) => JSON.parse(line)) : [];
const alive = (pid) => { try { process.kill(pid, 0); return true; } catch { return false; } };

/** One app launch on a profile. The app's userData is <profile>/LearnHarness. */
async function launch(profile, reportFile, extraEnv = {}, { expectWindow = true } = {}) {
	const env = Object.fromEntries(Object.entries(process.env).filter(([name]) => !name.startsWith("LH_") && !name.startsWith("NARUPROF_")));
	const browser = await puppeteer.launch({
		executablePath: ELECTRON,
		args: ["--no-sandbox", MAIN],
		userDataDir: path.join(profile, "LearnHarness"),
		env: { ...env, XDG_CONFIG_HOME: profile, NARUPROF_LAUNCHER: STUB, NARUPROF_STUB_REPORT: reportFile, NARUPROF_STUB_READY_MS: "1500", ...extraEnv },
		headless: false,
		defaultViewport: null,
		protocolTimeout: 60_000,
		// A failed startup must open no window, so do not wait for one.
		waitForInitialPage: expectWindow,
	});
	const electron = browser.process();
	const exited = new Promise((resolve) => electron.once("exit", (code, signal) => resolve({ code, signal })));
	cleanup.push(() => { if (electron.exitCode === null && electron.signalCode === null) electron.kill("SIGKILL"); });
	return { browser, electron, exited };
}

async function appPage(browser, port) {
	return until("the app window", async () => (await browser.pages()).find((page) => page.url().startsWith(`http://127.0.0.1:${port}`)));
}

/** Close the only window the way a user does, and wait for the whole app to exit. */
async function closeLikeAUser(app, page) {
	await page.close({ runBeforeUnload: false }).catch(() => {});
	return Promise.race([app.exited, sleep(30_000).then(() => ({ timeout: true }))]);
}

async function main() {
	fs.mkdirSync(OUT, { recursive: true });
	const profile = fs.mkdtempSync(path.join(os.tmpdir(), "naruprof-desktop-"));
	cleanup.push(() => fs.rmSync(profile, { recursive: true, force: true }));
	const userData = path.join(profile, "LearnHarness");

	// ── launch 1: fresh temporary profile ────────────────────────────────────────────────────────
	const report1 = path.join(profile, "launch-1.jsonl");
	const app1 = await launch(profile, report1);
	const start1 = await until("launcher start", () => readReport(report1).find((entry) => entry.event === "start"));
	const env1 = start1.env;
	check("the launcher received the drop-in seam (port, loopback, data/auth in userData, desktop mode)",
		/^\d+$/.test(env1.PORT) && env1.HOSTNAME === "127.0.0.1" && env1.LH_DATA_DIR === path.join(userData, "data")
		&& env1.LH_AUTH_FILE === path.join(userData, "auth.json") && env1.LH_DESKTOP_SERVER === "1", { env: { ...env1, secretFingerprint: undefined } });
	check("a fresh per-launch desktop capability (64 hex) reached the launcher", env1.secretIsHex64);
	check("the launcher got Electron's binary path for --browser-service, and a JS launcher runs on Electron's Node",
		env1.NARUPROF_DESKTOP_BINARY === ELECTRON && env1.ELECTRON_RUN_AS_NODE === "1");
	check("the sign-in IPC channel is inherited", start1.ipc === true);

	const page1 = await appPage(app1.browser, env1.PORT);
	await until("the page's API round trip", async () => (await page1.title()) === "settings:200");
	const entries1 = readReport(report1);
	const readyAt = entries1.find((entry) => entry.event === "ready")?.t;
	const firstDocument = entries1.find((entry) => entry.event === "request" && entry.dest === "document");
	check("the window loads only after the launcher is ready (page AND API)", readyAt && firstDocument && firstDocument.t >= readyAt,
		{ readyAt, firstDocumentAt: firstDocument?.t });
	const mainReads = entries1.filter((entry) => entry.event === "request" && entry.dest === "none" && entry.t < firstDocument.t
		&& (entry.path === "/api/settings" || entry.path === "/api/themes") && entry.capability === "valid");
	check("settings and themes were read through the facade with the capability before the window existed",
		mainReads.some((entry) => entry.path === "/api/settings") && mainReads.some((entry) => entry.path === "/api/themes"));
	const pageApi = entries1.find((entry) => entry.event === "request" && entry.path === "/api/settings" && entry.dest !== "none");
	const pageProbe = entries1.find((entry) => entry.event === "request" && entry.path === "/probe");
	check("the window's own /api request carries the injected capability", pageApi?.capability === "valid", { pageApi });
	check("a non-/api request from the window carries no capability", pageProbe?.capability === "none", { pageProbe });
	await until("the IPC round trip", () => readReport(report1).find((entry) => entry.event === "ipc-reply"));
	check("a read-only snapshot request over the sign-in IPC channel is answered", readReport(report1).find((entry) => entry.event === "ipc-reply")?.ok === true);
	await page1.screenshot({ path: path.join(OUT, "1-window.png") });

	const exit1 = await closeLikeAUser(app1, page1);
	const stop1 = readReport(report1).find((entry) => entry.event === "stop");
	check("closing the last window stops the launcher gracefully (SIGTERM) and the app exits", !exit1.timeout && stop1?.signal === "SIGTERM", { exit: exit1 });
	await sleep(300);
	check("no orphaned launcher after quit", !alive(start1.pid), { pid: start1.pid });

	// ── launch 2: the same profile again (upgrade / restart with a kept profile) ────────────────
	const report2 = path.join(profile, "launch-2.jsonl");
	const app2 = await launch(profile, report2);
	const start2 = await until("launcher start (second launch)", () => readReport(report2).find((entry) => entry.event === "start"));
	check("the second launch keeps the same data and auth locations", start2.env.LH_DATA_DIR === env1.LH_DATA_DIR && start2.env.LH_AUTH_FILE === env1.LH_AUTH_FILE);
	check("data written by the first launch is still there (launch counter 2)", start2.launches === 2, { launches: start2.launches });
	check("the desktop capability is per launch (differs from the first launch)", start2.env.secretFingerprint !== env1.secretFingerprint);
	const page2 = await appPage(app2.browser, start2.env.PORT);
	await until("second launch round trip", async () => (await page2.title()) === "settings:200");
	const exit2 = await closeLikeAUser(app2, page2);
	check("the second launch also shuts down cleanly", !exit2.timeout && readReport(report2).some((entry) => entry.event === "stop"));
	await sleep(300);
	check("no orphaned launcher after the second quit", !alive(start2.pid));
	evidence.ports = { first: env1.PORT, second: start2.env.PORT };

	// ── launch 3: a launcher that crashes before readiness (error state) ────────────────────────
	const crashProfile = fs.mkdtempSync(path.join(os.tmpdir(), "naruprof-desktop-crash-"));
	cleanup.push(() => fs.rmSync(crashProfile, { recursive: true, force: true }));
	const report3 = path.join(crashProfile, "launch-3.jsonl");
	const app3 = await launch(crashProfile, report3, { NARUPROF_STUB_MODE: "crash" }, { expectWindow: false });
	const mainLog = path.join(crashProfile, "LearnHarness", "logs", "main.log");
	const logged = await until("the startup failure in main.log", () => {
		const text = fs.existsSync(mainLog) ? fs.readFileSync(mainLog, "utf8") : "";
		return /startup failed: The launcher exited before it was ready \(code=3/.test(text) ? text : null;
	}, 30_000);
	check("a launcher crash before readiness is logged as a startup failure (error dialog shown, no window)", Boolean(logged)
		&& !readReport(report3).some((entry) => entry.event === "request" && entry.dest === "document"));
	// The modal error dialog waits for a human; the harness ends this run.
	app3.electron.kill("SIGKILL");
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
	for (const step of cleanup.reverse()) { try { step(); } catch { /* best effort */ } }
	evidence.finishedAt = new Date().toISOString();
	evidence.passed = !failed;
	fs.writeFileSync(path.join(OUT, "evidence.json"), JSON.stringify(evidence, null, "\t") + "\n");
	console.log(`${failed ? "FAILED" : "ALL CHECKS PASSED"}; evidence in ${OUT}`);
	process.exit(failed ? 1 : 0);
}
