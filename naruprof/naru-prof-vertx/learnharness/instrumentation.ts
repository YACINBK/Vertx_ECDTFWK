/** NaruProf renderer: no backend initialization here.
 *
 * The original started the legacy plugin host in the Next server process. In NaruProf the
 * backend plugin runtime belongs to NARU (behind the Vert.x facade), and plugin UI assets reach
 * the browser through Vert.x (/api/plugins/[id]/assets/...). Starting the legacy host here would
 * run a second, unsynchronised backend (and its store) inside the renderer, which the assignment
 * forbids ("framework page requests and server actions cannot silently invoke the old store or
 * agent"). The hook is kept, empty, so Next's lifecycle is unchanged.
 */
export async function register() {}
