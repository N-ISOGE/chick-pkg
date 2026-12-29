package chickpkg.crypto;

import java.io.IOException;
import java.util.Optional;

/**
 * Reserved interface slot for optional encrypted key-vault synchronization backends.
 * No cloud transport is bundled in the baseline portable build.
 */
public interface KeySyncBackend {
    record VaultBlob(byte[] bytes, String etag) {}

    Optional<VaultBlob> pullVaultBlob() throws IOException;

    String pushVaultBlob(byte[] blob, String expectedEtag) throws IOException;
}
