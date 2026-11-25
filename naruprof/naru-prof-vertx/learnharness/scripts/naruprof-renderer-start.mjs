#!/usr/bin/env node
/**
 * Integrated renderer launch (INTEGRATION-VERTX.md, "Renderer"): serves the built renderer
 * (.next/standalone) on an explicit address and port. `npm start` stays the original
 * `next start -H localhost`; this is the launch for the team run and for Kong's assembly.
 *
 *   npm run start:integrated        (after `npm run build`)
 *
 * Required environment (server only, never in a browser bundle):
 *   HOSTNAME                  bind address — the standalone server's hostname option
 *                             (team run: this computer's Tailscale IPv4)
 *   PORT                      bind port (team run: 3000)
 *   VERTX_URL                 the facade's reachable address for SSR reads
 *                             (team run: http://<VERTX_TS_IP>:8081; 127.0.0.1 does not work when
 *                             Vert.x listens only on the Tailscale address)
 *   RENDERER_TO_VERTX_TOKEN   the renderer's SSR credential
 * Optional:
 *   LH_DATA_DIR               an empty directory; the renderer never reads the legacy store
 *
 * Browser URLs stay relative, so pages, reloads and navigation go back through Kong.
 */
import { spawn } from "node:child_process";
import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";

const RENDERER = path.resolve(import.meta.dirname, "..");
const SERVER = path.join(RENDERER, ".next", "standalone");

const missing = ["HOSTNAME", "PORT", "VERTX_URL", "RENDERER_TO_VERTX_TOKEN"].filter((name) => !process.env[name]);
if (missing.length > 0) {
	console.error(`renderer: missing ${missing.join(", ")} (see scripts/naruprof-renderer-start.mjs)`);
	process.exit(2);
}
if (!fs.existsSync(path.join(SERVER, "server.js"))) {
	console.error("renderer: not built — run `npm run build` first");
	process.exit(2);
}
// The standalone server needs its static files beside it (as scripts/build-server.mjs does for packaging).
fs.cpSync(path.join(RENDERER, ".next", "static"), path.join(SERVER, ".next", "static"), { recursive: true });
fs.cpSync(path.join(RENDERER, "public"), path.join(SERVER, "public"), { recursive: true });

const dataDir = process.env.LH_DATA_DIR ?? fs.mkdtempSync(path.join(os.tmpdir(), "naruprof-renderer-"));
// Keep only what the renderer needs: no model keys or other service credentials.
const env = Object.fromEntries(Object.entries(process.env).filter(([name]) =>
	!name.endsWith("_API_KEY") && !/^(GATEWAY_TO|VERTX_TO|TWIN_TO)_/.test(name) && !name.startsWith("LH_")));
console.log(`renderer: http://${process.env.HOSTNAME}:${process.env.PORT}/ (SSR reads via ${process.env.VERTX_URL})`);
const child = spawn(process.execPath, ["server.js"], {
	cwd: SERVER,
	stdio: "inherit",
	env: { ...env, NODE_ENV: "production", NEXT_TELEMETRY_DISABLED: "1", LH_DATA_DIR: dataDir, LH_AUTH_FILE: path.join(dataDir, "auth.json") },
});
for (const signal of ["SIGINT", "SIGTERM"]) process.on(signal, () => child.kill(signal));
child.on("exit", (code, signal) => process.exit(signal ? 1 : (code ?? 1)));
