package com.emtdev.tus.core.defaults;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.UploadUrlResolver;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Default URL layout: {@code POST {basePath}} creates, {@code {basePath}/{id}} addresses an upload.
 * <p>
 * {@code Location} is relative by default ({@code /files/abc}): clients resolve it against the URL
 * they called, which works behind any proxy that keeps the path. For absolute URLs:
 * <ul>
 *   <li>{@link #publicBaseUrl(String)}: a fixed public origin, e.g. {@code https://uploads.example.com};
 *       the safest choice behind proxies, as nothing is taken from request headers;</li>
 *   <li>{@link #absolute(boolean)}: built per request from the connection's scheme (the adapter knows
 *       about TLS) and the {@code Host} header, and, when proxy headers are trusted, from RFC 7239
 *       {@code Forwarded} or else {@code X-Forwarded-Proto} / {@code X-Forwarded-Host}. Trust proxy
 *       headers only behind a proxy that overwrites them. Values are validated (scheme http/https,
 *       a plain host[:port]); default ports are dropped.</li>
 * </ul>
 * Methods are {@code protected} so subclasses can change one piece only.
 */
public class PathUploadUrlResolver implements UploadUrlResolver {

    private static final Pattern HOST = Pattern.compile("(?:[A-Za-z0-9.-]+|\\[[0-9A-Fa-f:.]+\\])(?::\\d{1,5})?");

    private final String basePath;
    private final boolean absolute;
    private final boolean trustForwardedHeaders;
    private final String publicBaseUrl;

    public PathUploadUrlResolver(String basePath) {
        this(basePath, false, false, null);
    }

    protected PathUploadUrlResolver(String basePath, boolean absolute, boolean trustForwardedHeaders, String publicBaseUrl) {
        this.basePath = normalize(basePath);
        this.absolute = absolute;
        this.trustForwardedHeaders = trustForwardedHeaders;
        this.publicBaseUrl = publicBaseUrl;
    }

    /** Copy that emits absolute {@code Location} URLs built from each request. */
    public PathUploadUrlResolver absolute(boolean trustForwardedHeaders) {
        return new PathUploadUrlResolver(basePath, true, trustForwardedHeaders, null);
    }

    /**
     * Copy that emits absolute URLs under a fixed public origin, e.g.
     * {@code https://uploads.example.com} or {@code https://example.com/api} (a path prefix a proxy
     * adds in front of {@code basePath}). URLs under it are also accepted in {@code Upload-Concat}.
     */
    public PathUploadUrlResolver publicBaseUrl(String baseUrl) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        URI uri = URI.create(baseUrl);
        if (uri.getScheme() == null || uri.getHost() == null
                || !(uri.getScheme().equalsIgnoreCase("http") || uri.getScheme().equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("publicBaseUrl must be an absolute http(s) URL: " + baseUrl);
        }
        String trimmed = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return new PathUploadUrlResolver(basePath, true, false, trimmed);
    }

    public String basePath() {
        return basePath;
    }

    @Override
    public boolean isCreationUrl(TusRequestContext context) {
        String path = context.path();
        return path.equals(basePath) || path.equals(basePath + "/");
    }

    @Override
    public Optional<String> resolveUploadId(TusRequestContext context, String pathOrUrl) {
        String candidate = pathOrUrl;
        if (publicBaseUrl != null && candidate != null && candidate.startsWith(publicBaseUrl + "/")) {
            candidate = candidate.substring(publicBaseUrl.length()); // public URL → the path this server sees
        }
        String path = extractPath(candidate);
        if (path == null) {
            return Optional.empty();
        }
        String prefix = basePath.equals("/") ? "/" : basePath + "/";
        if (!path.startsWith(prefix)) {
            return Optional.empty();
        }
        String id = path.substring(prefix.length());
        return isValidId(id) ? Optional.of(id) : Optional.empty();
    }

    @Override
    public String location(TusRequestContext context, String uploadId) {
        String path = (basePath.equals("/") ? "" : basePath) + "/" + uploadId;
        if (publicBaseUrl != null) {
            return publicBaseUrl + path;
        }
        if (!absolute) {
            return path;
        }
        String scheme = scheme(context);
        return scheme + "://" + withoutDefaultPort(scheme, host(context)) + path;
    }

    /** The client's scheme: a trusted proxy's word, else the connection's. Always http or https. */
    protected String scheme(TusRequestContext context) {
        if (trustForwardedHeaders) {
            Optional<String> proto = forwardedParameter(context, "proto")
                    .or(() -> firstToken(context, "X-Forwarded-Proto"))
                    .map(v -> v.toLowerCase(Locale.ROOT))
                    .filter(v -> v.equals("http") || v.equals("https"));
            if (proto.isPresent()) {
                return proto.get();
            }
        }
        return context.scheme();
    }

    /** The host[:port] the client used: a trusted proxy's word, else {@code Host}. Validated. */
    protected String host(TusRequestContext context) {
        if (trustForwardedHeaders) {
            Optional<String> host = forwardedParameter(context, "host")
                    .or(() -> firstToken(context, "X-Forwarded-Host"))
                    .filter(v -> HOST.matcher(v).matches());
            if (host.isPresent()) {
                return host.get();
            }
        }
        return context.headers().first("Host")
                .map(String::strip)
                .filter(v -> HOST.matcher(v).matches())
                .orElseThrow(() -> new IllegalStateException("Absolute Location requires a valid Host header"));
    }

    /** An id is a single non-empty segment of URL-unreserved characters. */
    protected boolean isValidId(String id) {
        if (id.isEmpty() || id.length() > 255) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean unreserved = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~';
            if (!unreserved) {
                return false;
            }
        }
        return !id.equals(".") && !id.equals("..");
    }

    /** A parameter of the first element of an RFC 7239 {@code Forwarded} header (the client's side). */
    private static Optional<String> forwardedParameter(TusRequestContext context, String name) {
        Optional<String> header = context.headers().first("Forwarded");
        if (header.isEmpty()) {
            return Optional.empty();
        }
        String first = header.get().split(",", 2)[0];
        for (String pair : first.split(";")) {
            int equals = pair.indexOf('=');
            if (equals > 0 && pair.substring(0, equals).strip().equalsIgnoreCase(name)) {
                String value = pair.substring(equals + 1).strip();
                if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                    value = value.substring(1, value.length() - 1);
                }
                return value.isEmpty() ? Optional.empty() : Optional.of(value);
            }
        }
        return Optional.empty();
    }

    private static Optional<String> firstToken(TusRequestContext context, String header) {
        return context.headers().first(header)
                .map(v -> v.split(",", 2)[0].strip())
                .filter(v -> !v.isEmpty());
    }

    private static String withoutDefaultPort(String scheme, String host) {
        if ((scheme.equals("https") && host.endsWith(":443")) || (scheme.equals("http") && host.endsWith(":80"))) {
            return host.substring(0, host.lastIndexOf(':'));
        }
        return host;
    }

    private static String extractPath(String pathOrUrl) {
        if (pathOrUrl == null || pathOrUrl.isEmpty()) {
            return null;
        }
        try {
            URI uri = new URI(pathOrUrl);
            return uri.getRawPath();
        } catch (URISyntaxException e) {
            return null;
        }
    }

    private static String normalize(String basePath) {
        Objects.requireNonNull(basePath, "basePath");
        String path = basePath.strip();
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        while (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }
}
