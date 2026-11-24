/**
 * Minimal Electron entry used ONLY by scripts/naruprof-renderer-evidence.mjs: one plain window
 * that Puppeteer drives over the DevTools port. It loads nothing but the local single-origin
 * URL the harness navigates to. This is a test browser, not the desktop app (Phase 6).
 */
const { app, BrowserWindow } = require("electron");

app.whenReady().then(() => {
	const window = new BrowserWindow({
		width: 1280,
		height: 860,
		show: true,
		webPreferences: { contextIsolation: true, nodeIntegration: false, sandbox: true },
	});
	void window.loadURL("about:blank");
});

app.on("window-all-closed", () => app.quit());
