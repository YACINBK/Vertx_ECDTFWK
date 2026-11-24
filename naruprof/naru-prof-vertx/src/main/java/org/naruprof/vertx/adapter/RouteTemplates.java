package org.naruprof.vertx.adapter;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Path templates from {@code implementation-prompts/contracts/learnharness-routes.md}. Used only
 * to log a template instead of a concrete path (which may carry learner file names or IDs).
 * Admission, method refusal and 404s stay NARU decisions: unmatched paths are still forwarded.
 */
final class RouteTemplates {
    static final List<String> INVENTORY = List.of(
            "/api/activity/abort",
            "/api/activity",
            "/api/chat",
            "/api/chats/[id]/artifact-ui",
            "/api/chats/[id]/dismiss",
            "/api/chats/[id]/images/[snapshotId]",
            "/api/chats/[id]/markdown",
            "/api/chats/[id]",
            "/api/chats/[id]/settings",
            "/api/chats/[id]/side-chats/[threadId]",
            "/api/chats/[id]/side-chats/[threadId]/stop",
            "/api/chats/[id]/side-chats",
            "/api/chats/[id]/steer",
            "/api/chats/[id]/stream",
            "/api/chats",
            "/api/claude-code",
            "/api/custom-provider",
            "/api/events",
            "/api/graph/costs",
            "/api/graph/coverage/extract",
            "/api/graph/import",
            "/api/graph/nodes/[id]",
            "/api/graph/positions",
            "/api/graph/render-settings",
            "/api/graph",
            "/api/graph/sources",
            "/api/graph/status",
            "/api/jobs",
            "/api/keys/[id]",
            "/api/keys",
            "/api/models",
            "/api/plugins/[id]/assets/[...file]",
            "/api/plugins/[id]/call",
            "/api/plugins/[id]/documents/markdown",
            "/api/plugins/[id]",
            "/api/plugins",
            "/api/search",
            "/api/settings/[section]",
            "/api/settings/prompts/[...segment]",
            "/api/settings/prompts",
            "/api/settings",
            "/api/stt/token",
            "/api/subscriptions/browser",
            "/api/subscriptions",
            "/api/themes/[id]",
            "/api/themes",
            "/api/naruprof/twin/summary");

    private static final List<Compiled> COMPILED = INVENTORY.stream()
            .map(template -> new Compiled(template, compile(template)))
            .sorted((left, right) -> Integer.compare(specificity(right.template()), specificity(left.template())))
            .toList();

    private RouteTemplates() {
    }

    static String templateOf(String path) {
        String normalized = path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        for (Compiled compiled : COMPILED) {
            if (compiled.pattern().matcher(normalized).matches()) {
                return compiled.template();
            }
        }
        return "/api/<unlisted>";
    }

    private static Pattern compile(String template) {
        StringBuilder regex = new StringBuilder("^");
        for (String segment : template.substring(1).split("/")) {
            regex.append('/');
            if (segment.startsWith("[...")) {
                regex.append(".+");
            } else if (segment.startsWith("[")) {
                regex.append("[^/]+");
            } else {
                regex.append(Pattern.quote(segment));
            }
        }
        return Pattern.compile(regex.append('$').toString());
    }

    /** Literal segments outrank parameters, so /api/chats/[id]/stream beats a catch-all. */
    private static int specificity(String template) {
        int score = 0;
        for (String segment : template.substring(1).split("/")) {
            score += segment.startsWith("[...") ? 1 : segment.startsWith("[") ? 2 : 3;
        }
        return score;
    }

    private record Compiled(String template, Pattern pattern) {
    }
}
