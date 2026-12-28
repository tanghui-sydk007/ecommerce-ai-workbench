package preview;

import com.sun.net.httpserver.Headers;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import preview.PreviewContinuity.Binding;
import preview.PreviewContinuity.Routes;
import static preview.PreviewContinuity.attachment;
import static preview.PreviewContinuity.restore;

/** Executed by the delivery tests without a listener, database or object store. */
public final class PreviewContinuityTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static void rejects(Runnable action) {
        try {
            action.run();
            throw new AssertionError("Expected rejection");
        } catch (IllegalArgumentException expected) {
            // Deny the entire configuration or binding snapshot.
        }
    }

    private static void origins() {
        var routes = new Routes("edge.invalid", 8443, "first.invalid", "second.invalid");
        var path = URI.create("/");
        var headers = new Headers();
        headers.set("Host", routes.upstream() + ":" + routes.port());
        for (var name : List.of(routes.original(), routes.alias())) {
            headers.set("X-Forwarded-Host", name + ":443");
            headers.remove("Origin");
            check(routes.accepts("GET", path, headers));
            check(!routes.accepts("POST", path, headers));
            headers.set("Origin", "https://" + name);
            check(routes.accepts("POST", path, headers));
            check(!routes.accepts("GET", URI.create("//" + name), headers));
            check(!routes.accepts("GET", URI.create("https://" + name), headers));
            headers.add("Origin", "https://" + name);
            check(!routes.accepts("POST", path, headers));
        }
        headers.set("Origin", "https://" + routes.original());
        headers.set("X-Forwarded-Host", routes.alias());
        check(!routes.accepts("POST", path, headers));
        headers.remove("Origin");
        headers.add("X-Forwarded-Host", routes.original());
        check(!routes.accepts("GET", path, headers));
        headers.set("X-Forwarded-Host", "sub." + routes.alias());
        check(!routes.accepts("GET", path, headers));
        headers.set("X-Forwarded-Host", routes.original());
        headers.set("Host", routes.upstream());
        check(!routes.accepts("GET", path, headers));
        rejects(() -> new Routes(routes.upstream(), routes.port(), routes.original(), routes.original()));
    }

    private static void restart() {
        var old = new Binding<>(UUID.randomUUID(), 1, 20);
        var peer = new Binding<>(UUID.randomUUID(), 2, 30);
        var rows = List.of(peer, old);
        var before = restore(rows, 2, 10);
        var after = restore(List.of(old, peer), 2, 11);
        check(before.equals(after));
        check(after.get(old.tag()).slot() == old.slot());
        check(!after.containsKey(UUID.randomUUID()));
        check(restore(rows, 2, 20).equals(Map.of(peer.tag(), peer)));
        rejects(() -> restore(rows, 1, 10));
        rejects(() -> restore(List.of(old, new Binding<>(peer.tag(), old.slot(), 30)), 2, 20));
        rejects(() -> restore(List.of(old, new Binding<>(old.tag(), peer.slot(), 30)), 2, 10));
        // The adapter reads each tag as a separate String, including equal database values.
        var tag = UUID.randomUUID().toString();
        var first = new Binding<>(tag, 1, 15);
        var second = new Binding<>(new String(tag), 2, 30);
        rejects(() -> restore(List.of(first, second), 2, 20));
        check(restore(List.of(first), 2, 10).get(second.tag()).equals(first));
        rejects(() -> new Binding<>(old.tag(), 0, 20));
    }

    private static void downloads() {
        var body = UUID.randomUUID().toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        for (int status : List.of(401, 403, 404, 409, 503)) {
            check(attachment(status, body, () -> { throw new AssertionError(); }).isEmpty());
        }
        check(attachment(200, null, () -> { throw new AssertionError(); }).isEmpty());
        var hit = attachment(200, body, body::clone).orElseThrow();
        check(hit.cacheHit() && java.util.Arrays.equals(hit.bytes(), body));
        byte[] different = body.clone();
        different[0] ^= 1;
        var miss = attachment(200, body, () -> different).orElseThrow();
        check(!miss.cacheHit() && miss.bytes() == body);
        check(!attachment(200, body, () -> null).orElseThrow().cacheHit());
    }

    public static void main(String[] args) {
        origins();
        restart();
        downloads();
    }
}
