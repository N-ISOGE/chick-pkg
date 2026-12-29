package chickpkg.ui;

/**
 * One line in the subscriptions tree. Detail rows carry the IDs of their parent,
 * so selecting any line targets the same subscription or published package.
 */
public record PackageTreeRow(String text, String subscriptionId, String publishedId) {
    static PackageTreeRow group(String text) {
        return new PackageTreeRow(text, null, null);
    }

    @Override
    public String toString() {
        return text;
    }
}
