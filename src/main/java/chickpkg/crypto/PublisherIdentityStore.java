package chickpkg.crypto;

import chickpkg.pkg.ChickPkgToml;

import java.io.IOException;
import java.util.List;

/**
 * Minimal identity-store boundary separating public profile metadata from private key material
 * and enforcing strict 2-tier key isolation (offline publisher keys vs online package IPNS keys).
 */
public interface PublisherIdentityStore {
    List<PublisherProfileMeta> listProfiles() throws IOException;

    PublisherProfileMeta createProfile(String displayName, ChickPkgToml.KeyScope scope, String boundPackageId) throws IOException;

    PublisherProfileMeta renameProfile(String keyId, String newDisplayName) throws IOException;

    void deleteProfile(String keyId) throws IOException;

    PublisherSigner openSigner(String keyId) throws IOException;

    PublisherProfileMeta bindPackageId(String keyId, String packageId) throws IOException;

    String exportPackageKeyPkcs8Pem(String keyId) throws IOException;
}
