import { NextResponse, type NextRequest } from "next/server";
import { apiRequestRefusal } from "./src/server/desktop-access.ts";

/** NaruProf renderer: the application API is not served here.
 *
 * Kong routes every application `/api` request to the Vert.x facade, which enforces the original
 * desktop-capability / browser Host-and-origin policy and relays to NARU. The renderer still
 * contains the original `app/api` route files (the compatibility baseline NARU ports), but they
 * must never run in the renderer: they would read and write the legacy store and start the
 * legacy agent. So every `/api` request that reaches the renderer directly, including the
 * streamed documents route the original exempted, is refused before any handler runs.
 *
 * Defence in depth: the original policy is still applied first, unchanged, so a refused caller
 * gets exactly the original 403; a caller the policy would admit gets 404 (not served here).
 */
export function proxy(request: NextRequest) {
	const refusal = apiRequestRefusal(request);
	if (refusal) {
		return NextResponse.json({ error: refusal }, { status: 403, headers: { "Cache-Control": "no-store" } });
	}
	return NextResponse.json(
		{ error: "The application API is served by the NaruProf facade, not by the renderer." },
		{ status: 404, headers: { "Cache-Control": "no-store" } },
	);
}

export const config = {
	// All of /api, with no exemptions. Must remain static literals.
	matcher: ["/api", "/api/:path*"],
};
