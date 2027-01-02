package chickpkg.ipfs;

import java.io.IOException;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.regex.Pattern;

/** Canonical base36 libp2p-key CIDv1 with an inline Ed25519 public key. */
public final class IpnsId {
    private static final Pattern IPNS_ID_PATTERN = Pattern.compile("k51[0-9a-z]{59}");

    private IpnsId() {}

    public static byte[] decode(String ipnsId) throws IOException {
        if (ipnsId == null || !IPNS_ID_PATTERN.matcher(ipnsId).matches()) {
            throw new IOException("Unsupported IPNS CIDv1 key format: " + ipnsId);
        }
        byte[] raw;
        try {
            raw = new BigInteger(ipnsId.substring(1), 36).toByteArray();
        } catch (NumberFormatException e) {
            throw new IOException("Invalid base36 IPNS ID: " + ipnsId, e);
        }
        int off = (raw.length == 41 && raw[0] == 0) ? 1 : 0;
        if (raw.length - off != 40) {
            throw new IOException("Unexpected IPNS CIDv1 byte length: " + (raw.length - off));
        }
        if (raw[off] != 0x01 || raw[off + 1] != 0x72 || raw[off + 2] != 0x00 || raw[off + 3] != 0x24
                || raw[off + 4] != 0x08 || raw[off + 5] != 0x01 || raw[off + 6] != 0x12 || raw[off + 7] != 0x20) {
            throw new IOException("IPNS ID is not an Ed25519 libp2p-key CIDv1: " + ipnsId);
        }
        return Arrays.copyOfRange(raw, off + 8, off + 40);
    }
}
