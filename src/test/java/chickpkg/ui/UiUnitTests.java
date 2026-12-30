package chickpkg.ui;

import java.util.List;
import java.util.Locale;

/**
 * Direct headless-safe unit tests for PackageTreeRow and PublishBanner enums/localization.
 */
public final class UiUnitTests {
    private UiUnitTests() {}

    public static void runAll() {
        testPackageTreeRow();
        testPublishBannerHeadlessStages();
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void testPackageTreeRow() {
        PackageTreeRow group = PackageTreeRow.group("Subscriptions");
        check("Subscriptions".equals(group.toString()), "group row toString returns text");
        check(group.subscriptionId() == null && group.publishedId() == null, "group row has null IDs");

        PackageTreeRow detail = new PackageTreeRow("Pack A (INSTALLED)", "pack-a", "pub-a");
        check("Pack A (INSTALLED)".equals(detail.toString()), "detail row toString returns text");
        check("pack-a".equals(detail.subscriptionId()) && "pub-a".equals(detail.publishedId()),
                "detail row preserves subscription and published IDs");
    }

    private static void testPublishBannerHeadlessStages() {
        // Headless-safe: accesses static enum metadata and PanelText without starting the JavaFX Toolkit.
        check(PublishBanner.Kind.values().length == 2, "PublishBanner.Kind has PUBLISH and SYNC");
        check(PublishBanner.Kind.valueOf("PUBLISH") == PublishBanner.Kind.PUBLISH, "PUBLISH kind");
        check(PublishBanner.Kind.valueOf("SYNC") == PublishBanner.Kind.SYNC, "SYNC kind");

        PublishBanner.Stage[] stages = PublishBanner.Stage.values();
        check(stages.length == 10, "PublishBanner.Stage has all 10 lifecycle stages");
        for (Locale locale : List.of(Locale.ENGLISH, Locale.JAPANESE, Locale.KOREAN)) {
            for (PublishBanner.Stage stage : stages) {
                String key = "pub.stage." + stage.name().toLowerCase(Locale.ROOT);
                String label = PanelText.t(locale, key);
                check(label != null && !label.isBlank() && !label.equals(key),
                        "missing localized label for " + key + " in " + locale);
            }
        }
    }
}
