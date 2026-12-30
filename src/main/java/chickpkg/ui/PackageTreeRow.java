package chickpkg.ui;

/**
 * One line in the subscriptions tree. Detail rows carry the IDs of their parent,
 * so selecting any line targets the same subscription or published package, plus an optional
 * clean {@code copyValue} (CID, MFS path, IPNS ID, PeerID, or local path) for clipboard copy.
 */
public record PackageTreeRow(String text, String subscriptionId, String publishedId, String copyValue) {
    public PackageTreeRow(String text, String subscriptionId, String publishedId) {
        this(text, subscriptionId, publishedId, null);
    }

    static PackageTreeRow group(String text) {
        return new PackageTreeRow(text, null, null, null);
    }

    public boolean hasCopyValue() {
        return copyValue != null && !copyValue.isBlank();
    }

    @Override
    public String toString() {
        return text;
    }
}
