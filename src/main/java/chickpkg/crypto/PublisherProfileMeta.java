package chickpkg.crypto;

import chickpkg.pkg.ChickPkgToml;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Public-only metadata for a locally stored key profile.
 * Never holds private key bytes; safe to pass across UI, CLI, and reconcile layers.
 */
public record PublisherProfileMeta(
        String keyId,
        String displayName,
        String kuboKeyName,
        String keyAlgo,
        String keyFormat,
        ChickPkgToml.KeyScope keyScope,
        String publicKeyB64,
        String ipnsId,
        String boundPackageId,
        long createdAtEpochMs,
        long lastUsedAtEpochMs,
        SyncState syncState
) {
    public enum SyncState { LOCAL_ONLY, SYNCED_KUBO, PENDING_SYNC, DRIFT }

    public PublisherProfileMeta {
        keyId = Objects.requireNonNull(keyId, "keyId");
        displayName = (displayName == null || displayName.isBlank()) ? keyId : displayName.trim();
        kuboKeyName = (kuboKeyName == null || kuboKeyName.isBlank()) ? keyId : kuboKeyName.trim();
        keyAlgo = (keyAlgo == null || keyAlgo.isBlank()) ? ChickPkgKeyStore.DEFAULT_KEY_ALGO : keyAlgo;
        keyFormat = (keyFormat == null || keyFormat.isBlank()) ? ChickPkgKeyStore.DEFAULT_KEY_FORMAT : keyFormat;
        keyScope = keyScope == null ? ChickPkgToml.KeyScope.publisher : keyScope;
        publicKeyB64 = Objects.requireNonNull(publicKeyB64, "publicKeyB64");
        ipnsId = Objects.requireNonNull(ipnsId, "ipnsId");
        boundPackageId = boundPackageId == null ? "" : boundPackageId;
        syncState = syncState == null
                ? (keyScope == ChickPkgToml.KeyScope.publisher ? SyncState.LOCAL_ONLY : SyncState.PENDING_SYNC)
                : syncState;
    }

    public boolean isPublisher() {
        return keyScope == ChickPkgToml.KeyScope.publisher;
    }

    public boolean isPackageKey() {
        return keyScope == ChickPkgToml.KeyScope.package_scope;
    }

    /** Public metadata map (safe for CLI/RPC output — never includes private key material). */
    public Map<String, Object> toPublicMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key_id", keyId);
        m.put("display_name", displayName);
        m.put("name", kuboKeyName);
        m.put("kubo_key_name", kuboKeyName);
        m.put("key_algo", keyAlgo);
        m.put("key_format", keyFormat);
        m.put("key_scope", keyScope.wireValue());
        m.put("public_key", publicKeyB64);
        m.put("ipns_id", ipnsId);
        m.put("created_at_epoch_ms", createdAtEpochMs);
        m.put("last_used_at_epoch_ms", lastUsedAtEpochMs);
        m.put("sync_state", syncState.name());
        if (!boundPackageId.isBlank()) m.put("bound_package_id", boundPackageId);
        return m;
    }
}
