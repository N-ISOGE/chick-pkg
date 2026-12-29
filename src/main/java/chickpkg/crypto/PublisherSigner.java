package chickpkg.crypto;

import java.io.IOException;

/**
 * Capability handle for signing canonical package payloads with an offline publisher key.
 */
public interface PublisherSigner {
    PublisherProfileMeta meta();

    byte[] sign(byte[] canonicalPayload) throws IOException;
}
