package preview;

import com.sun.net.httpserver.Headers;
import java.net.URI;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Pure checks for an opt-in preview adapter. No server, storage client or identity provider. */
public final class PreviewContinuity {
    private PreviewContinuity() {}

    /** Only use behind a TLS proxy which replaces, rather than appends, the forwarded host. */
    public record Routes(String upstream, int port, String original, String alias) {
        private static final Pattern NAME = Pattern.compile(
                "(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}");

        public Routes {
            if (!validName(upstream) || !validName(original) || !validName(alias)
                    || original.equals(alias) || port < 1 || port > 65535) {
                throw new IllegalArgumentException("Invalid preview routes");
            }
        }

        private static boolean validName(String name) {
            return name != null && name.length() <= 253 && NAME.matcher(name).matches();
        }

        private static String single(Headers headers, String name) {
            var values = headers.get(name);
            return values != null && values.size() == 1 ? values.get(0) : null;
        }

        /** Verifies routing only. The adapter must still authorize each operation independently. */
        public boolean accepts(String method, URI target, Headers headers) {
            boolean write = "POST".equals(method);
            if (!write && !"GET".equals(method) && !"HEAD".equals(method)) return false;
            if (target.isAbsolute() || target.getRawAuthority() != null || !target.getRawPath().startsWith("/"))
                return false;
            if (!(upstream + ":" + port).equalsIgnoreCase(single(headers, "Host"))) return false;
            String value = single(headers, "X-Forwarded-Host");
            if (value == null || !value.chars().allMatch(c -> c < 128)) return false;
            String host = value.toLowerCase(Locale.ROOT);
            if (host.endsWith(":443")) host = host.substring(0, host.length() - 4);
            if (!original.equals(host) && !alias.equals(host)) return false;
            if (!write && !headers.containsKey("Origin")) return true;
            return ("https://" + host).equals(single(headers, "Origin"));
        }
    }

    /** The tag is an opaque lookup key from the trusted binding store, never a request's workspace id. */
    public record Binding<K>(K tag, int slot, long expiresAt) {
        public Binding {
            Objects.requireNonNull(tag);
            if (slot <= 0 || expiresAt <= 0) throw new IllegalArgumentException("Invalid binding");
        }
    }

    /** Reject ambiguous snapshots before publishing anything. Expiry does not free or reassign a slot. */
    public static <K> Map<K, Binding<K>> restore(Iterable<Binding<K>> rows, int capacity, long now) {
        if (capacity <= 0 || now < 0) throw new IllegalArgumentException("Invalid snapshot bounds");
        var occupied = new HashSet<Integer>();
        var bindings = new HashMap<K, Binding<K>>();
        for (Binding<K> row : rows) {
            if (row.slot() > capacity || !occupied.add(row.slot())
                    || bindings.putIfAbsent(row.tag(), row) != null) {
                throw new IllegalArgumentException("Inconsistent workspace snapshot");
            }
        }
        bindings.values().removeIf(row -> row.expiresAt() <= now);
        return Map.copyOf(bindings);
    }

    public record Attachment(byte[] bytes, boolean cacheHit) {}

    /** The canonical body must come from the authorized backend response for this exact download. */
    public static Optional<Attachment> attachment(int status, byte[] canonical, Supplier<byte[]> cached) {
        if (status != 200 || canonical == null) return Optional.empty();
        byte[] copy = cached.get();
        if (copy != null && MessageDigest.isEqual(copy, canonical))
            return Optional.of(new Attachment(copy, true));
        return Optional.of(new Attachment(canonical, false));
    }
}
