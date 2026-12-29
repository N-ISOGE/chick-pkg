package chickpkg.pkg;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Lightweight structured message emitted by backend services so UIs can localize
 * warnings, details, and progress updates while keeping English fallback text for CLI/JSON.
 */
public record LocalizedMessage(String key, List<String> args, String fallback) {
    public LocalizedMessage {
        key = Objects.toString(key, "");
        args = args == null ? List.of() : List.copyOf(args);
        fallback = Objects.toString(fallback, "");
    }

    public static LocalizedMessage of(String key, String fallback, Object... args) {
        if (args == null || args.length == 0) {
            return new LocalizedMessage(key, List.of(), fallback);
        }
        List<String> list = new ArrayList<>(args.length);
        for (Object arg : args) {
            list.add(Objects.toString(arg, ""));
        }
        return new LocalizedMessage(key, list, fallback);
    }

    public static LocalizedMessage fallbackOnly(String fallback) {
        return new LocalizedMessage("", List.of(), fallback);
    }
}
