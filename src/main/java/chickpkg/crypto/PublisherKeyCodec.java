package chickpkg.crypto;

import java.io.IOException;
import java.math.BigInteger;
import java.util.Arrays;

/**
 * Closed allowlist of the publisher key encodings that {@code [[subpackages]]} and {@code [sabun]} may declare.
 * Every format has exactly one accepted spelling per key. An unknown format fails closed.
 */
public final class PublisherKeyCodec {
    public static final String LIBP2P_KEY_CIDV1 = "libp2p-key-cidv1";
    public static final String ED25519_RAW_B64 = "ed25519-raw-b64";
    public static final String MULTIKEY = "multikey";
    public static final String DEFAULT_FORMAT = LIBP2P_KEY_CIDV1;

    private static final String BASE58BTC = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";
    private static final BigInteger RADIX = BigInteger.valueOf(58);
    /** An Ed25519 multikey has 48 characters. The cap only bounds the big-integer work on hostile input. */
    private static final int MAX_MULTIKEY_LENGTH = 64;

    private PublisherKeyCodec() {}

    /** Decodes {@code key} under the declared {@code format} into the raw 32-byte Ed25519 public key. */
    public static byte[] decodePublisherKey(String key, String format) throws IOException {
        if (key == null || format == null) throw new IOException("Missing publisher key or format");
        return switch (format) {
            case LIBP2P_KEY_CIDV1 -> ChickPkgKeyStore.rawPublicKeyFromIpnsId(key);
            case ED25519_RAW_B64 -> ChickPkgKeyStore.decodeCanonicalBase64(key, 32);
            case MULTIKEY -> decodeMultikey(key);
            default -> throw new IOException("Unsupported publisher key format: " + format);
        };
    }

    private static byte[] decodeMultikey(String key) throws IOException {
        if (!key.startsWith("z") || key.length() > MAX_MULTIKEY_LENGTH)
            throw new IOException("Invalid multikey: expected a base58btc Ed25519 key with prefix 'z'");
        BigInteger number = BigInteger.ZERO;
        for (int i = 1; i < key.length(); i++) {
            int digit = BASE58BTC.indexOf(key.charAt(i));
            if (digit < 0) throw new IOException("Invalid multikey: not base58btc");
            number = number.multiply(RADIX).add(BigInteger.valueOf(digit));
        }
        byte[] payload = number.toByteArray();
        if (payload[0] == 0) payload = Arrays.copyOfRange(payload, 1, payload.length);
        if (payload.length != 34) throw new IOException("Invalid multikey: expected 34 bytes");
        if (payload[0] != (byte) 0xed || payload[1] != 0x01)
            throw new IOException("Invalid multikey: not an Ed25519 public key");
        // Leading '1' digits (zero bytes) vanish in the number, so only the round trip rejects them.
        if (!("z" + encodeBase58(payload)).equals(key)) throw new IOException("Non-canonical multikey");
        return Arrays.copyOfRange(payload, 2, 34);
    }

    /** The payload starts with 0xed, so leading zero bytes need no representation here. */
    private static String encodeBase58(byte[] payload) {
        var text = new StringBuilder();
        for (var number = new BigInteger(1, payload); number.signum() > 0; number = number.divide(RADIX))
            text.append(BASE58BTC.charAt(number.mod(RADIX).intValue()));
        return text.reverse().toString();
    }
}
