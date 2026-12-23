package io.github.fuuko.mw;

import java.util.Locale;

final class UpdatePolicy {
    private UpdatePolicy() {}

    public static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b & 255));
        return out.toString();
    }
}
