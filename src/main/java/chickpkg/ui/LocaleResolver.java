package chickpkg.ui;

import chickpkg.json.JsonCodec;
import chickpkg.pkg.ChickPkgConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Picks the GUI locale from an ordered chain of sources; the first source naming a supported language wins:
 * 1. {@code --locale <tag>}, 2. {@code CHICK_PKG_LOCALE} / {@code -Dchickpkg.locale},
 * 3. config.toml {@code [ui] locale} ({@code "auto"} falls through), 4. the host's {@code config_sys.json} /
 * {@code config_player.json} {@code locale} or {@code language} field (read-only; unreadable files are skipped),
 * 5. the JVM default locale, else English.
 */
final class LocaleResolver {
    static final String ENV_VAR = "CHICK_PKG_LOCALE";
    static final String SYSTEM_PROPERTY = "chickpkg.locale";
    private static final List<String> HOST_CONFIG_FILES = List.of("config_sys.json", "config_player.json");
    private static final long MAX_HOST_CONFIG_BYTES = 4L * 1024 * 1024;

    private final List<Supplier<String>> chain;
    private final Locale systemDefault;

    LocaleResolver(String cliTag, UnaryOperator<String> env, UnaryOperator<String> sysProps,
            Path dataDir, Path gameRoot, Locale systemDefault) {
        this.chain = List.of(
                () -> cliTag,
                () -> env.apply(ENV_VAR),
                () -> sysProps.apply(SYSTEM_PROPERTY),
                () -> configLocale(dataDir),
                () -> hostLocale(gameRoot));
        this.systemDefault = systemDefault;
    }

    /** Resolver over the real process environment, system properties and default locale. */
    static LocaleResolver forProcess(String cliTag, Path dataDir, Path gameRoot) {
        return new LocaleResolver(cliTag, System::getenv, System::getProperty, dataDir, gameRoot, Locale.getDefault());
    }

    Locale resolve() {
        for (Supplier<String> source : chain) {
            Locale locale = supported(source.get());
            if (locale != null) return locale;
        }
        Locale fallback = systemDefault == null ? null : supported(systemDefault.toLanguageTag());
        return fallback == null ? Locale.ENGLISH : fallback;
    }

    /**
     * A tag whose primary language subtag is exactly {@code ko} / {@code ja} / {@code en} ({@code _} or {@code -}
     * separated) maps to the shipped language; anything else (incl. "auto" and e.g. {@code kok-IN}) is null.
     */
    static Locale supported(String tag) {
        if (tag == null) return null;
        String t = tag.trim().replace('_', '-').toLowerCase(Locale.ROOT);
        int dash = t.indexOf('-');
        switch (dash < 0 ? t : t.substring(0, dash)) {
            case "ko": return Locale.KOREAN;
            case "ja": return Locale.JAPANESE;
            case "en": return Locale.ENGLISH;
            default: return null;
        }
    }

    private static String configLocale(Path dataDir) {
        if (dataDir == null) return null;
        try {
            return ChickPkgConfig.load(dataDir).uiLocale;
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    private static String hostLocale(Path gameRoot) {
        if (gameRoot == null) return null;
        for (String name : HOST_CONFIG_FILES) {
            Path file = gameRoot.resolve(name);
            try {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_HOST_CONFIG_BYTES)
                    continue;
                var json = JsonCodec.parseObject(Files.readString(file, StandardCharsets.UTF_8));
                for (String key : List.of("locale", "language")) {
                    String value = JsonCodec.asString(json, key);
                    if (supported(value) != null) return value;
                }
            } catch (IOException | RuntimeException unreadable) {
                // Missing, unreadable or malformed host files never block the GUI.
            }
        }
        return null;
    }
}
