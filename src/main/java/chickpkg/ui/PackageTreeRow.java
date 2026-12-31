package chickpkg.ui;

/**
 * One line in the subscriptions tree. Detail rows carry the IDs of their parent,
 * so selecting any line targets the same subscription, subpackage, or published package.
 */
public record PackageTreeRow(String text, String subscriptionId, String publishedId, String subpackageId) {
    public PackageTreeRow(String text, String subscriptionId, String publishedId) {
        this(text, subscriptionId, publishedId, null);
    }

    static PackageTreeRow group(String text) {
        return new PackageTreeRow(text, null, null, null);
    }

    public static PackageTreeRow subpackage(String text, String subscriptionId, String subpackageId) {
        return new PackageTreeRow(text, subscriptionId, null, subpackageId);
    }

    public boolean isSubpackage() {
        return subpackageId != null && !subpackageId.isBlank();
    }

    @Override
    public String toString() {
        return text;
    }
}
