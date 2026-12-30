package chickpkg.crypto;

import java.io.IOException;
import java.util.Locale;

/**
 * Trust-boundary role of a signing key: {@code publisher} keys sign offline and never leave this computer;
 * {@code package} keys are 1:1 IPNS pointer keys that may be exported to Kubo.
 */
public enum KeyScope {
    publisher, package_scope;

    public String wireValue() {
        return this == publisher ? "publisher" : "package";
    }

    public static KeyScope parse(String raw) throws IOException {
        if (raw == null || raw.isBlank()) return publisher;
        return parseOptional(raw);
    }

    /** Returns null when omitted/blank so callers can inherit the signing key's scope. */
    public static KeyScope parseOptional(String raw) throws IOException {
        if (raw == null || raw.isBlank()) return null;
        String v = raw.trim().toLowerCase(Locale.ROOT);
        if ("publisher".equals(v)) return publisher;
        if ("package".equals(v)) return package_scope;
        throw new IOException("Invalid key_scope (expected 'publisher' or 'package'): " + raw);
    }
}
