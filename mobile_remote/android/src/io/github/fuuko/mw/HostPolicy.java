package io.github.fuuko.mw;

import java.net.URI;
import java.util.Locale;

/** One ASCII DNS name, with HTTPS and port 443 fixed by the app. No URL or IP literals. */
final class HostPolicy {
    private HostPolicy() {}

    static String normalize(String value) {
        if (value == null || value.length() > 253 || !value.matches("[A-Za-z0-9.-]+")) return null;
        String host = value.toLowerCase(Locale.ROOT);
        String[] labels = host.split("\\.", -1);
        if (labels.length < 2 || !labels[labels.length - 1].matches("[a-z]{2,63}")) return null;
        for (String label : labels) {
            if (label.startsWith("xn--") || !label.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) return null;
        }
        if (host.endsWith(".invalid") || host.endsWith(".localhost") || host.endsWith(".example")
                || host.equals("appassets.androidplatform.net")) return null;
        return host;
    }

    static boolean accepts(String host, String raw) {
        if (host == null || raw == null || raw.indexOf('\\') != -1) return false;
        try {
            URI value = URI.create(raw);
            String authority = value.getRawAuthority();
            return "https".equalsIgnoreCase(value.getScheme()) && host.equalsIgnoreCase(value.getHost())
                    && (host.equalsIgnoreCase(authority) || (host + ":443").equalsIgnoreCase(authority));
        } catch (IllegalArgumentException ignored) { return false; }
    }
}
