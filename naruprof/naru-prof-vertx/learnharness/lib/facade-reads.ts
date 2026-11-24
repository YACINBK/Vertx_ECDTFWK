/**
 * Server-rendered reads through the Vert.x facade (NaruProf assignment, step 5:
 * "Adapt server-side imports in app/layout.tsx, app/page.tsx, app/chat/new/page.tsx and
 * app/chat/[id]/page.tsx to facade reads (settings, themes, record, liveness/compaction,
 * turnError)").
 *
 * The renderer no longer touches the legacy store or agent. Each read is a direct SSR call to
 * Vert.x with the renderer's own service credential (integration contract: "A direct SSR call
 * uses its distinct renderer credential and only reads data needed by the four page/layout
 * entry points"). Vert.x limits that credential to exactly these three reads:
 *   GET /api/settings, GET /api/themes, GET /api/chats/{id}
 *
 * Every value is the one the pages read before, from the same source function:
 *   readSettingsRecord()           == GET /api/settings → settings
 *   readThemeBoot()                == settings.appearance + GET /api/themes → src/core resolution
 *   getChat / isTurnRunning /
 *   compactionInFlight / turnFailure == GET /api/chats/{id} → record, turnInFlight, compacting, turnError
 *
 * Configuration (server environment only; never NEXT_PUBLIC, so never in a browser bundle):
 *   VERTX_URL                 default http://127.0.0.1:8081 (contract development default)
 *   RENDERER_TO_VERTX_TOKEN   required
 */
import {
	effectiveColors,
	resolveTheme,
	themeVars,
	type AppearanceSettings,
	type ChatRecord,
	type Theme,
	type UserSettings,
} from "@/src/core";

if (typeof window !== "undefined") {
	throw new Error("lib/facade-reads is server-only: it carries the renderer's service credential.");
}

/** The facade could not answer; the page cannot be rendered truthfully. */
export class FacadeUnavailableError extends Error {
	constructor(message: string, options?: { cause?: unknown }) {
		super(message, options);
		this.name = "FacadeUnavailableError";
	}
}

export interface ThemeBoot {
	appearance: AppearanceSettings | undefined;
	theme: Theme;
	vars: Record<string, string>;
}

/** The chat page's first-paint data: the record plus its live state. */
export interface ChatView {
	record: Pick<ChatRecord, "id" | "title" | "kind" | "messages">;
	turnInFlight: boolean;
	compacting: boolean;
	turnError: string | undefined;
}

const READ_TIMEOUT_MS = 10_000;

function facadeBase(): string {
	return (process.env.VERTX_URL ?? "http://127.0.0.1:8081").replace(/\/+$/, "");
}

function rendererCredential(): string {
	const token = process.env.RENDERER_TO_VERTX_TOKEN;
	if (!token) {
		throw new FacadeUnavailableError("RENDERER_TO_VERTX_TOKEN is not configured for the renderer.");
	}
	return token;
}

async function read(path: string): Promise<Response> {
	const token = rendererCredential();
	try {
		return await fetch(`${facadeBase()}${path}`, {
			method: "GET",
			headers: { authorization: `Bearer ${token}`, accept: "application/json" },
			cache: "no-store",
			signal: AbortSignal.timeout(READ_TIMEOUT_MS),
		});
	} catch (error) {
		throw new FacadeUnavailableError(`The application facade did not answer ${path}.`, { cause: error });
	}
}

async function json<T>(path: string): Promise<T> {
	const response = await read(path);
	if (!response.ok) {
		throw new FacadeUnavailableError(`The application facade answered ${response.status} for ${path}.`);
	}
	return (await response.json()) as T;
}

/** Same value as readSettingsRecord(): the raw settings record, or null. */
export async function readSettingsRecord(): Promise<UserSettings | null> {
	const body = await json<{ settings: UserSettings | null }>("/api/settings");
	return body.settings ?? null;
}

/**
 * Same value as readThemeBoot(): the record's appearance, the active theme (builtin or custom,
 * Default when its file is gone) and its CSS variables, resolved by the same src/core functions.
 */
export async function readThemeBoot(): Promise<ThemeBoot> {
	const [record, themes] = await Promise.all([
		readSettingsRecord(),
		json<{ themes: Theme[] }>("/api/themes"),
	]);
	const appearance = record?.appearance;
	const theme = resolveTheme(appearance?.theme, themes.themes ?? []);
	return { appearance, theme, vars: themeVars(effectiveColors(theme, appearance), theme.mode) };
}

/** The chat record with its live state, or null when the chat does not exist (404). */
export async function readChatView(id: string): Promise<ChatView | null> {
	const response = await read(`/api/chats/${encodeURIComponent(id)}`);
	if (response.status === 404) return null;
	if (!response.ok) {
		throw new FacadeUnavailableError(`The application facade answered ${response.status} for the chat record.`);
	}
	const body = (await response.json()) as ChatRecord & {
		turnInFlight?: boolean;
		compacting?: boolean;
		turnError?: string;
	};
	return {
		record: { id: body.id, title: body.title, kind: body.kind, messages: body.messages },
		turnInFlight: body.turnInFlight === true,
		compacting: body.compacting === true,
		turnError: body.turnError,
	};
}
