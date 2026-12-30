package chickpkg.pkg;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Structured backend message: a UI text key, its string arguments, and the English fallback that
 * CLI/JSON output keeps using. Pure {@code java.util}; UIs resolve the key into their own locale.
 */
public record LocalizedMessage(String key, List<String> args, String fallback) {
    public LocalizedMessage {
        key = Objects.toString(key, "");
        args = args == null ? List.of() : List.copyOf(args);
        fallback = Objects.toString(fallback, "");
    }

    public static LocalizedMessage of(String key, String fallback, Object... args) {
        List<String> list = new ArrayList<>(args == null ? 0 : args.length);
        if (args != null) for (Object arg : args) list.add(Objects.toString(arg, ""));
        return new LocalizedMessage(key, list, fallback);
    }

    /** Text without a UI key (e.g. a message from a lower layer); shown verbatim. */
    public static LocalizedMessage fallbackOnly(String fallback) {
        return new LocalizedMessage("", List.of(), fallback);
    }

    /** Write-through view for callers that still collect plain text: each added message appends its fallback. */
    public static List<LocalizedMessage> fallbackSink(List<String> target) {
        return new AbstractList<>() {
            @Override
            public boolean add(LocalizedMessage message) {
                return target.add(message.fallback());
            }

            @Override
            public LocalizedMessage get(int index) {
                return fallbackOnly(target.get(index));
            }

            @Override
            public int size() {
                return target.size();
            }
        };
    }
}
