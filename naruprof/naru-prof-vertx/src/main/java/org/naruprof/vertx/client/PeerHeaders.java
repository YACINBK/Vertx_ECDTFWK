package org.naruprof.vertx.client;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.naruprof.vertx.contract.transport.Header;

/**
 * Header handling for the private Vert.x → NARU hop.
 *
 * <p>NARU ports the original route handlers, several of which run their own browser checks
 * against the <em>original public request context</em>: custom-provider mutations, subscription
 * controls and Claude Code status compare {@code Origin} with the addressed {@code Host} and
 * scheme, read {@code Sec-Fetch-Site} and the {@code x-learnharness-*} request markers, and in
 * desktop mode re-check the window capability. Kong preserves that context for exactly this
 * purpose ("Preserve the public Host and scheme necessary for the original browser checks").
 * So the context is carried through unchanged:
 *
 * <ul>
 *   <li>forwarded: original {@code Host}, {@code Origin}, {@code Sec-Fetch-Site},
 *       {@code x-learnharness-*} (including the desktop capability, already validated by
 *       Vert.x), and {@code X-Forwarded-Proto}, which the adapter keeps only when it came from
 *       the authenticated gateway;</li>
 *   <li>stripped: the caller's service credentials ({@code Authorization}, replaced by the
 *       Vert.x → NARU credential), hop-by-hop headers and any other forwarding metadata.</li>
 * </ul>
 */
final class PeerHeaders {
    private static final Set<String> HOP_BY_HOP = Set.of(
            "connection", "keep-alive", "proxy-connection", "transfer-encoding", "te", "trailer",
            "upgrade", "proxy-authorization", "proxy-authenticate");

    /** Caller-supplied credentials and untrusted forwarding metadata. */
    private static final Set<String> NEVER_FORWARDED = Set.of("authorization", "forwarded", "x-real-ip");

    private PeerHeaders() {
    }

    static List<Header> request(List<Header> publicHeaders) {
        Set<String> nominated = connectionNominated(publicHeaders);
        return publicHeaders.stream()
                .filter(header -> {
                    String name = header.name().toLowerCase(Locale.ROOT);
                    return !HOP_BY_HOP.contains(name)
                            && !NEVER_FORWARDED.contains(name)
                            && (!name.startsWith("x-forwarded-") || name.equals("x-forwarded-proto"))
                            && !nominated.contains(name);
                })
                .toList();
    }

    static List<Header> response(List<Header> peerHeaders) {
        Set<String> nominated = connectionNominated(peerHeaders);
        return peerHeaders.stream()
                .filter(header -> {
                    String name = header.name().toLowerCase(Locale.ROOT);
                    return !HOP_BY_HOP.contains(name) && !nominated.contains(name);
                })
                .toList();
    }

    /** True when the public request carries an entity that must be streamed upstream. */
    static boolean hasBody(List<Header> publicHeaders) {
        for (Header header : publicHeaders) {
            String name = header.name().toLowerCase(Locale.ROOT);
            if (name.equals("transfer-encoding")) {
                return true;
            }
            if (name.equals("content-length")) {
                try {
                    return Long.parseLong(header.value().trim()) > 0;
                } catch (NumberFormatException error) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Set<String> connectionNominated(List<Header> headers) {
        return headers.stream()
                .filter(header -> header.name().equalsIgnoreCase("connection"))
                .flatMap(header -> Arrays.stream(header.value().split(",")))
                .map(value -> value.trim().toLowerCase(Locale.ROOT))
                .filter(value -> !value.isEmpty())
                .collect(Collectors.toSet());
    }
}
