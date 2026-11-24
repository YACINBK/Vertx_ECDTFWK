/** NaruProf Phase 6: the desktop launcher seam (electron/launcher.cjs), without Electron. */
import assert from "node:assert/strict";
import { EventEmitter } from "node:events";
import { createServer, type Server } from "node:http";
import { createRequire } from "node:module";
import type { AddressInfo } from "node:net";
import path from "node:path";
import { describe, it } from "node:test";

const require = createRequire(import.meta.url);
const launcher = require("../electron/launcher.cjs");
const SECRET = "s".repeat(64);

describe("launcher resolution and drop-in environment", () => {
	it("prefers NARUPROF_LAUNCHER and runs a JavaScript launcher on Electron's Node", () => {
		const resolved = launcher.resolveLauncher({ env: { NARUPROF_LAUNCHER: "dev/launcher.mjs" }, resourcesPath: "/r", execPath: "/bin/app", platform: "linux" });
		assert.deepEqual(resolved, { command: "/bin/app", args: [path.resolve("dev/launcher.mjs")], runAsNode: true, target: path.resolve("dev/launcher.mjs") });
	});
	it("uses the packaged Resources/naruprof slot, preferring launcher.exe then launcher.cmd on Windows", () => {
		assert.equal(launcher.resolveLauncher({ env: {}, resourcesPath: "/r", execPath: "/bin/app", platform: "darwin" }).command, path.join("/r", "naruprof", "launcher"));
		const cmdOnly = launcher.resolveLauncher({ env: {}, resourcesPath: "C:/r", execPath: "app.exe", platform: "win32", exists: (p: string) => p.endsWith("launcher.cmd") });
		assert.equal(cmdOnly.command, path.join("C:/r", "naruprof", "launcher.cmd"));
		assert.equal(cmdOnly.runAsNode, false);
	});
	it("passes exactly the old server child's seam, adds the desktop binary, and never leaks ELECTRON_RUN_AS_NODE to a native launcher", () => {
		const base = { PATH: "/usr/bin", ELECTRON_RUN_AS_NODE: "1" };
		const env = launcher.launcherEnv({ baseEnv: base, runAsNode: false, port: 4321, dataDir: "/u/data", authFile: "/u/auth.json", secret: SECRET, desktopBinary: "/bin/app" });
		assert.equal(env.ELECTRON_RUN_AS_NODE, undefined);
		assert.deepEqual({ PORT: env.PORT, HOSTNAME: env.HOSTNAME, LH_DATA_DIR: env.LH_DATA_DIR, LH_AUTH_FILE: env.LH_AUTH_FILE, LH_DESKTOP_SERVER: env.LH_DESKTOP_SERVER,
			LH_DESKTOP_API_SECRET: env.LH_DESKTOP_API_SECRET, NARUPROF_DESKTOP_BINARY: env.NARUPROF_DESKTOP_BINARY, PATH: env.PATH },
		{ PORT: "4321", HOSTNAME: "127.0.0.1", LH_DATA_DIR: "/u/data", LH_AUTH_FILE: "/u/auth.json", LH_DESKTOP_SERVER: "1", LH_DESKTOP_API_SECRET: SECRET, NARUPROF_DESKTOP_BINARY: "/bin/app", PATH: "/usr/bin" });
		assert.equal(launcher.launcherEnv({ baseEnv: base, runAsNode: true, port: 1, dataDir: "", authFile: "", secret: SECRET, desktopBinary: "" }).ELECTRON_RUN_AS_NODE, "1");
		assert.equal(base.ELECTRON_RUN_AS_NODE, "1", "the caller's environment object is not mutated");
	});
});

/** A stand-in public origin: the page and the capability-gated API become ready independently. */
async function origin(state: { page: number; api: number; seenCapability?: string | null }) {
	const server: Server = createServer((request, response) => {
		if (request.url === "/api/settings") {
			state.seenCapability = request.headers["x-learnharness-desktop"] as string | undefined ?? null;
			response.writeHead(request.headers["x-learnharness-desktop"] === SECRET ? state.api : 403).end("{}");
		} else {
			response.writeHead(state.page).end("<html></html>");
		}
	});
	await new Promise<void>(resolve => server.listen(0, "127.0.0.1", resolve));
	return { url: `http://127.0.0.1:${(server.address() as AddressInfo).port}`, close: () => new Promise(resolve => server.close(resolve)) };
}

describe("launcher readiness", () => {
	it("waits until BOTH the page and the API (with the desktop capability) answer 200", async () => {
		const state = { page: 503, api: 503 };
		const target = await origin(state);
		try {
			let ready = false;
			const waiting = launcher.waitForLauncher(target.url, SECRET, { retryMs: 20, timeoutMs: 5000 }).then(() => { ready = true; });
			await new Promise(resolve => setTimeout(resolve, 80));
			state.page = 200;
			await new Promise(resolve => setTimeout(resolve, 80));
			assert.equal(ready, false, "a renderer alone is not ready: Vert.x and NARU must answer too");
			state.api = 200;
			await waiting;
			assert.equal((state as { seenCapability?: string }).seenCapability, SECRET);
		} finally {
			await target.close();
		}
	});
	it("rejects promptly when the launcher exits before it is ready", async () => {
		const child = Object.assign(new EventEmitter(), { exitCode: 2, signalCode: null });
		await assert.rejects(launcher.waitForLauncher("http://127.0.0.1:9", SECRET, { child, retryMs: 10, timeoutMs: 5000 }), /exited before it was ready \(code=2/);
	});
	it("rejects with what was missing when the deadline passes", async () => {
		const target = await origin({ page: 200, api: 503 });
		try {
			await assert.rejects(launcher.waitForLauncher(target.url, SECRET, { retryMs: 10, timeoutMs: 60 }), /did not become ready .* \(page 200, API 503\)/);
		} finally {
			await target.close();
		}
	});
	it("is cancellable by quitting", async () => {
		const controller = new AbortController();
		controller.abort(new Error("quit during startup"));
		await assert.rejects(launcher.waitForLauncher("http://127.0.0.1:9", SECRET, { signal: controller.signal }), /quit during startup/);
	});
});

describe("launcher stop", () => {
	function fakeChild({ exitsOn }: { exitsOn: string[] }) {
		const signals: string[] = [];
		const child = Object.assign(new EventEmitter(), {
			exitCode: null as number | null, signalCode: null as string | null,
			kill(signal: string) {
				signals.push(signal);
				if (exitsOn.includes(signal)) setTimeout(() => { child.signalCode = signal; child.emit("exit", null, signal); }, 5);
			},
		});
		return { child, signals };
	}
	it("is idempotent: every caller shares one stop that resolves when the launcher exited", async () => {
		const { child, signals } = fakeChild({ exitsOn: ["SIGTERM"] });
		const first = launcher.stopProcess(child, { graceMs: 1000 });
		const second = launcher.stopProcess(child, { graceMs: 1000 });
		assert.equal(first, second);
		await first;
		assert.deepEqual(signals, ["SIGTERM"]);
	});
	it("escalates to SIGKILL after the grace when the launcher ignores SIGTERM", async () => {
		const { child, signals } = fakeChild({ exitsOn: ["SIGKILL"] });
		await launcher.stopProcess(child, { graceMs: 30 });
		assert.deepEqual(signals, ["SIGTERM", "SIGKILL"]);
	});
	it("resolves at once for no launcher or one that already exited", async () => {
		await launcher.stopProcess(null);
		const { child, signals } = fakeChild({ exitsOn: [] });
		child.exitCode = 0;
		await launcher.stopProcess(child);
		assert.deepEqual(signals, []);
	});
});
