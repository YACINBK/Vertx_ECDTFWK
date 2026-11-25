package org.naruprof.vertx.adapter;

import io.vertx.core.http.HttpServerRequest;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.naruprof.vertx.config.VertxProperties;

/**
 * Public boundary checks for every {@code /api} request, in this order:
 *
 * <ol>
 *   <li>Authenticate the hop: Kong's {@code GATEWAY_TO_VERTX_TOKEN} or the renderer's
 *       {@code RENDERER_TO_VERTX_TOKEN} (integration contract, "Profile, addresses and trust").</li>
 *   <li>Renderer (SSR) callers may only perform the reads the four page/layout entry points need.</li>
 *   <li>Gateway callers get the original LearnHarness policy, ported from
 *       {@code learnharness/proxy.ts} and {@code src/server/desktop-access.ts}: the desktop window
 *       capability in desktop mode, or the browser Host / cross-site write checks in browser mode.
 *       Unlike the source's Proxy matcher, the streamed documents/markdown route is not exempted
 *       here: the source enforces the identical policy inside that handler.</li>
 * </ol>
 */
final class PublicAccessPolicy {
    static final String DESKTOP_REFUSAL = "Desktop API access requires the trusted LearnHarness window.";
    static final String HOST_REFUSAL = "This host name is not allowed. Use localhost or an IP address, "
            + "or add the name to LH_ALLOWED_HOSTS.";
    static final String CROSS_SITE_REFUSAL = "Cross-site requests to the LearnHarness API are not allowed.";

    private static final Set<String> READ_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    private static final Pattern IPV4 = Pattern.compile(
            "^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");
    /** SSR reads: settings/theme boot (layout, home, new chat) and the chat record (chat page). */
    private static final Pattern RENDERER_READS = Pattern.compile(
            "^/api/(settings|themes|chats/[^/]+)$");

    private final byte[] gatewayToken;
    private final byte[] rendererToken;
    private final VertxProperties.Security security;

    PublicAccessPolicy(VertxProperties.Security security) {
        this.security = security;
        this.gatewayToken = security.gatewayToken().getBytes(StandardCharsets.UTF_8);
        this.rendererToken = security.rendererToken().getBytes(StandardCharsets.UTF_8);
    }

    record Refusal(int status, String message) {
    }

    Optional<Refusal> check(HttpServerRequest request) {
        String supplied = bearer(request.getHeader("authorization"));
        if (supplied != null && constantTimeEquals(supplied, gatewayToken)) {
            return Optional.ofNullable(gatewayRefusal(request)).map(message -> new Refusal(403, message));
        }
        if (supplied != null && constantTimeEquals(supplied, rendererToken)) {
            boolean allowed = READ_METHODS.contains(request.method().name())
                    && !request.method().name().equals("OPTIONS")
                    && RENDERER_READS.matcher(request.path()).matches();
            return allowed
                    ? Optional.empty()
                    : Optional.of(new Refusal(403, "Renderer credential is limited to server-rendered reads."));
        }
        return Optional.of(new Refusal(401, "A trusted gateway or renderer credential is required."));
    }

    /** True when the hop is the authenticated gateway (the only caller whose forwarded scheme is trusted). */
    boolean gatewayCaller(HttpServerRequest request) {
        String supplied = bearer(request.getHeader("authorization"));
        return supplied != null && constantTimeEquals(supplied, gatewayToken);
    }

    private String gatewayRefusal(HttpServerRequest request) {
        if (security.browserOnlyMode()) {
            return browserRefusal(request);
        }
        return desktopAuthorized(request.getHeader("x-learnharness-desktop")) ? null : DESKTOP_REFUSAL;
    }

    private boolean desktopAuthorized(String supplied) {
        String expected = security.desktopApiSecret();
        if (expected.length() < 64 || supplied == null) {
            return false;
        }
        return constantTimeEquals(supplied, expected.getBytes(StandardCharsets.UTF_8));
    }

    private String browserRefusal(HttpServerRequest request) {
        String host = request.getHeader("host");
        if (!hostAllowed(host)) {
            return HOST_REFUSAL;
        }
        if (READ_METHODS.contains(request.method().name())) {
            return null;
        }
        String site = request.getHeader("sec-fetch-site");
        String origin = request.getHeader("origin");
        if ((site != null && !site.equals("same-origin"))
                || (origin != null && !origin.equals(addressedOrigin(request, host)))) {
            return CROSS_SITE_REFUSAL;
        }
        return null;
    }

    /**
     * Origin the browser addressed. Host is the original public Host preserved by Kong; the scheme
     * is Kong's generated X-Forwarded-Proto. Only this authenticated gateway hop reaches here, so
     * the forwarded scheme is trusted; any other forwarded header is ignored.
     */
    private static String addressedOrigin(HttpServerRequest request, String host) {
        String proto = request.getHeader("x-forwarded-proto");
        String scheme = proto == null ? "http" : proto.trim().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return null;
        }
        try {
            URI addressed = new URI(scheme + "://" + host + "/");
            if (addressed.getRawUserInfo() != null || addressed.getHost() == null) {
                return null;
            }
            int port = addressed.getPort();
            boolean defaultPort = port == -1 || (scheme.equals("http") && port == 80)
                    || (scheme.equals("https") && port == 443);
            return scheme + "://" + addressed.getHost().toLowerCase(Locale.ROOT) + (defaultPort ? "" : ":" + port);
        } catch (Exception error) {
            return null;
        }
    }

    /** Port of {@code browserHostAllowed}: localhost names and IP literals, else LH_ALLOWED_HOSTS. */
    boolean hostAllowed(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        String hostname;
        try {
            hostname = new URI("http://" + host + "/").getHost();
        } catch (Exception error) {
            return false;
        }
        if (hostname == null) {
            return false;
        }
        hostname = hostname.toLowerCase(Locale.ROOT);
        if (hostname.equals("localhost") || hostname.endsWith(".localhost")) {
            return true;
        }
        if (IPV4.matcher(hostname).matches()) {
            return true;
        }
        if (hostname.startsWith("[") && hostname.endsWith("]")) {
            String literal = hostname.substring(1, hostname.length() - 1);
            try {
                // A literal containing ':' is parsed, never resolved through DNS.
                return literal.contains(":") && InetAddress.getByName(literal) != null;
            } catch (Exception error) {
                return false;
            }
        }
        return security.allowedHosts().contains(hostname);
    }

    private static String bearer(String authorization) {
        if (authorization == null || authorization.length() < 7
                || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        return authorization.substring(7).trim();
    }

    private static boolean constantTimeEquals(String supplied, byte[] expected) {
        return MessageDigest.isEqual(supplied.getBytes(StandardCharsets.UTF_8), expected);
    }
}
