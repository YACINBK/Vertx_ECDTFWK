"use strict";
/**
 * NaruProf desktop launcher supervision (Phase 6, approved 2026-11-24).
 *
 * The integrated launcher (Kong's) replaces the old Next server child as a DROP-IN: Electron
 * allocates the loopback port and starts it with the same environment the server child got
 * (PORT, HOSTNAME, LH_DATA_DIR, LH_AUTH_FILE, LH_DESKTOP_SERVER, LH_DESKTOP_API_SECRET) plus the
 * Node IPC channel the ChatGPT/subscription lease relays use, and polls the public origin for
 * readiness. One supervisor per child: Electron supervises the launcher only; the launcher
 * supervises the services it starts. Interface parked for confirmation with Kong at integration.
 */
const { spawn } = require("node:child_process");
const fs = require("node:fs");
const http = require("node:http");
const path = require("node:path");
const { HEADER } = require("./desktop-api.cjs");

const READY_TIMEOUT_MS = 120_000;
const STOP_GRACE_MS = 10_000;

/** Where the launcher is: NARUPROF_LAUNCHER (dev/tests) or the packaged Resources/naruprof slot. */
function resolveLauncher({ env, resourcesPath, execPath, platform, exists = fs.existsSync }) {
	let target;
	if (env.NARUPROF_LAUNCHER) {
		target = path.resolve(env.NARUPROF_LAUNCHER);
	} else {
		const dir = path.join(resourcesPath, "naruprof");
		target = platform === "win32"
			? [path.join(dir, "launcher.exe"), path.join(dir, "launcher.cmd")].find((candidate) => exists(candidate)) ?? path.join(dir, "launcher.exe")
			: path.join(dir, "launcher");
	}
	// A JavaScript launcher runs on Electron's bundled Node, like the old server child did.
	if (/\.(c|m)?js$/i.test(target)) return { command: execPath, args: [target], runAsNode: true, target };
	return { command: target, args: [], runAsNode: false, target };
}

/**
 * The drop-in environment. ELECTRON_RUN_AS_NODE is set only for a JavaScript launcher and is
 * removed otherwise: a native launcher's services must be able to start this binary normally
 * (e.g. `--browser-service`, whose path they receive as NARUPROF_DESKTOP_BINARY).
 */
function launcherEnv({ baseEnv, runAsNode, port, dataDir, authFile, secret, desktopBinary }) {
	const env = { ...baseEnv };
	delete env.ELECTRON_RUN_AS_NODE;
	return {
		...env,
		...(runAsNode ? { ELECTRON_RUN_AS_NODE: "1" } : {}),
		NODE_ENV: "production",
		PORT: String(port),
		HOSTNAME: "127.0.0.1", // loopback only, as before
		LH_DATA_DIR: dataDir,
		LH_AUTH_FILE: authFile,
		LH_DESKTOP_SERVER: "1",
		LH_DESKTOP_API_SECRET: secret,
		NARUPROF_DESKTOP_BINARY: desktopBinary,
	};
}

function startLauncher({ launcher, env, spawnImpl = spawn }) {
	return spawnImpl(launcher.command, launcher.args, {
		cwd: path.dirname(launcher.target),
		env,
		// Keys travel in env, never argv. The IPC channel carries the sign-in lease relays.
		stdio: ["ignore", "pipe", "pipe", "ipc"],
		// A .cmd launcher needs a shell on Windows; no caller-controlled arguments are passed.
		shell: process.platform === "win32" && /\.cmd$/i.test(launcher.target),
	});
}

/** The desktop capability header, or none (dev single origin runs without a secret). */
function capability(secret) {
	return secret ? { [HEADER]: secret } : {};
}

function get(url, headers) {
	return new Promise((resolve) => {
		const request = http.get(url, { headers, agent: false }, (response) => {
			response.resume();
			resolve(response.statusCode ?? 0);
		});
		request.setTimeout(5_000, () => request.destroy());
		request.on("error", () => resolve(0));
	});
}

/**
 * Ready when the public origin serves a page (renderer) AND an API read through it (Vert.x and
 * NARU) with the desktop capability. Rejects on timeout, abort, or the launcher exiting first.
 */
async function waitForLauncher(origin, secret, { child, signal, timeoutMs = READY_TIMEOUT_MS, retryMs = 250 } = {}) {
	const deadline = Date.now() + timeoutMs;
	for (;;) {
		if (signal?.aborted) throw signal.reason instanceof Error ? signal.reason : new Error("Launcher startup cancelled");
		if (child && (child.exitCode !== null || child.signalCode !== null)) {
			throw new Error(`The launcher exited before it was ready (code=${child.exitCode} signal=${child.signalCode})`);
		}
		const [page, api] = await Promise.all([get(`${origin}/`), get(`${origin}/api/settings`, capability(secret))]);
		if (page === 200 && api === 200) return;
		if (Date.now() > deadline) {
			throw new Error(`The application did not become ready at ${origin} within ${timeoutMs} ms (page ${page || "no answer"}, API ${api || "no answer"})`);
		}
		await new Promise((resolve) => setTimeout(resolve, retryMs));
	}
}

/**
 * Idempotent, bounded stop: SIGTERM, then SIGKILL after the grace. Every caller (quit, the last
 * window closing, the updater) gets the same promise, resolved when the launcher has exited.
 */
function stopProcess(child, { graceMs = STOP_GRACE_MS } = {}) {
	if (!child) return Promise.resolve();
	if (child.naruprofStopping) return child.naruprofStopping;
	child.naruprofStopping = new Promise((resolve) => {
		if (child.exitCode !== null || child.signalCode !== null) return resolve();
		const force = setTimeout(() => {
			try { child.kill("SIGKILL"); } catch { /* already gone */ }
		}, graceMs);
		child.once("exit", () => {
			clearTimeout(force);
			resolve();
		});
		try { child.kill("SIGTERM"); } catch { /* already gone */ }
	});
	return child.naruprofStopping;
}

/** GET a JSON document from the public origin with the desktop capability, or null. */
function readJson(origin, pathname, secret) {
	return new Promise((resolve) => {
		const request = http.get(`${origin}${pathname}`, { headers: { ...capability(secret), accept: "application/json" }, agent: false }, (response) => {
			let body = "";
			response.setEncoding("utf8");
			response.on("data", (chunk) => { body += chunk; });
			response.on("end", () => {
				if (response.statusCode !== 200) return resolve(null);
				try { resolve(JSON.parse(body)); } catch { resolve(null); }
			});
		});
		request.setTimeout(5_000, () => request.destroy());
		request.on("error", () => resolve(null));
	});
}

module.exports = { READY_TIMEOUT_MS, STOP_GRACE_MS, resolveLauncher, launcherEnv, startLauncher, waitForLauncher, stopProcess, readJson };
