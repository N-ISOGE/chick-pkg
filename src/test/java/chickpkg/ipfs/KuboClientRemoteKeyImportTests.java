package chickpkg.ipfs;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Package-private tests for KuboClient non-loopback HTTPS keyImportPkcs8Pem gates
 * (explicit remote opt-in, configured expected_peer_id, and live /api/v0/id verification).
 */
public final class KuboClientRemoteKeyImportTests {
    private KuboClientRemoteKeyImportTests() {}

    public static void runAll() throws Exception {
        URI remoteHttps = URI.create("https://remote-kubo.example.test:5001");
        String bearer = "super-secret-bearer-token-42";
        String pem = "-----BEGIN PRIVATE KEY-----\nSECRET_KEY_MATERIAL_999\n-----END PRIVATE KEY-----\n";
        String expectedPeer = "12D3KooWExpectedPeer11111111111111111111111111111111";
        String otherPeer = "12D3KooWUnexpectedPeer222222222222222222222222222222";
        String expectedKeyId = "k51qzi5uqu5dlvj2baxnqndepeb86cbk3ng7n3i46uzyxzyqj2xjonzllnv0v8";

        AtomicInteger idCalls = new AtomicInteger();
        AtomicInteger importCalls = new AtomicInteger();
        AtomicReference<String> livePeer = new AtomicReference<>(expectedPeer);
        AtomicInteger idStatus = new AtomicInteger(200);
        AtomicReference<String> lastAuthHeader = new AtomicReference<>("");

        HttpClient mockHttp = new StubHttpClient(req -> {
            lastAuthHeader.set(req.headers().firstValue("Authorization").orElse(""));
            String path = req.uri().getPath();
            if ("/api/v0/id".equals(path)) {
                idCalls.incrementAndGet();
                int st = idStatus.get();
                if (st != 200) return new StubResponse(req, st, "not found");
                return new StubResponse(req, 200, "{\"ID\":\"" + livePeer.get() + "\"}");
            }
            if ("/api/v0/key/import".equals(path)) {
                importCalls.incrementAndGet();
                return new StubResponse(req, 200, "{\"Name\":\"pub\",\"Id\":\"" + expectedKeyId + "\"}");
            }
            return new StubResponse(req, 404, "unexpected path: " + path);
        });

        // 1. Non-loopback HTTPS without explicit remote opt-in fails before any network call
        try (KuboClient client = new KuboClient(remoteHttps, bearer, false, expectedPeer,
                Duration.ofSeconds(2), Duration.ofSeconds(2), mockHttp)) {
            IOException err = expectIOException(() -> client.keyImportPkcs8Pem("pub", pem));
            check(err.getMessage().contains("--allow-remote-key-import"), "opt-in message: " + err.getMessage());
            checkNoSecrets(err.getMessage(), pem, bearer);
            check(idCalls.get() == 0 && importCalls.get() == 0, "0 requests without opt-in");
        }

        // 2. Non-loopback HTTPS without configured expected_peer_id fails before any network call
        try (KuboClient client = new KuboClient(remoteHttps, bearer, false, "",
                Duration.ofSeconds(2), Duration.ofSeconds(2), mockHttp)) {
            IOException err = expectIOException(() -> client.keyImportPkcs8Pem("pub", pem, true));
            check(err.getMessage().contains("expected_peer_id"), "missing expected_peer_id message: " + err.getMessage());
            checkNoSecrets(err.getMessage(), pem, bearer);
            check(idCalls.get() == 0 && importCalls.get() == 0, "0 requests without expected_peer_id");
        }

        // 3. Non-loopback HTTPS when peerId() returns a different PeerID fails and sends 0 key/import requests
        livePeer.set(otherPeer);
        try (KuboClient client = new KuboClient(remoteHttps, bearer, false, expectedPeer,
                Duration.ofSeconds(2), Duration.ofSeconds(2), mockHttp)) {
            IOException err = expectIOException(() -> client.keyImportPkcs8Pem("pub", pem, true));
            check(err.getMessage().contains("PeerID mismatch")
                    && err.getMessage().contains(expectedPeer)
                    && err.getMessage().contains(otherPeer), "mismatch message: " + err.getMessage());
            checkNoSecrets(err.getMessage(), pem, bearer);
            check(idCalls.get() == 1 && importCalls.get() == 0,
                    "1 /api/v0/id and 0 /api/v0/key/import on PeerID mismatch");
        }

        // 4. Non-loopback HTTPS when /api/v0/id is unavailable (404) fails closed with 0 key/import requests
        idCalls.set(0);
        idStatus.set(404);
        try (KuboClient client = new KuboClient(remoteHttps, bearer, false, expectedPeer,
                Duration.ofSeconds(2), Duration.ofSeconds(2), mockHttp)) {
            IOException err = expectIOException(() -> client.keyImportPkcs8Pem("pub", pem, true));
            check(err.getMessage().contains("/api/v0/id"), "unavailable /api/v0/id message: " + err.getMessage());
            checkNoSecrets(err.getMessage(), pem, bearer);
            check(idCalls.get() == 1 && importCalls.get() == 0, "0 /api/v0/key/import when /api/v0/id unavailable");
        }

        // 5. Non-loopback HTTPS succeeds when bearer auth, expected_peer_id match, and remote opt-in are all present
        idCalls.set(0);
        importCalls.set(0);
        idStatus.set(200);
        livePeer.set(expectedPeer);
        try (KuboClient client = new KuboClient(remoteHttps, bearer, false, expectedPeer,
                Duration.ofSeconds(2), Duration.ofSeconds(2), mockHttp)) {
            String importedId = client.keyImportPkcs8Pem("pub", pem, true);
            check(expectedKeyId.equals(importedId), "imported key ID matches");
            check(idCalls.get() == 1 && importCalls.get() == 1,
                    "expected 1 /api/v0/id and 1 /api/v0/key/import on success");
            check(("Bearer " + bearer).equals(lastAuthHeader.get()), "bearer token sent over HTTPS");

            // 6. PackageService.verifyKeyExportTarget enforces the same remote gates and allows pinned + opted-in remote import
            var cfg = new chickpkg.pkg.ChickPkgConfig();
            cfg.kuboEndpoint = remoteHttps.toString();
            cfg.kuboExpectedPeerId = expectedPeer;
            var state = new chickpkg.pkg.ChickPkgConfig.State();

            IOException noOptIn = expectIOException(() ->
                    chickpkg.pkg.PackageService.verifyKeyExportTarget(client, cfg, state, null));
            check(noOptIn.getMessage().contains("--allow-remote-key-import"), "verifyKeyExportTarget opt-in: " + noOptIn.getMessage());

            cfg.kuboExpectedPeerId = "";
            var optInOnly = new chickpkg.pkg.PackageService.KeyExportApproval(null, "", false, true);
            IOException noPin = expectIOException(() ->
                    chickpkg.pkg.PackageService.verifyKeyExportTarget(client, cfg, state, optInOnly));
            check(noPin.getMessage().contains("expected_peer_id"), "verifyKeyExportTarget pin: " + noPin.getMessage());

            cfg.kuboExpectedPeerId = expectedPeer;
            livePeer.set(otherPeer);
            IOException mismatch = expectIOException(() ->
                    chickpkg.pkg.PackageService.verifyKeyExportTarget(client, cfg, state, optInOnly));
            check(mismatch.getMessage().contains("PeerID mismatch"), "verifyKeyExportTarget mismatch: " + mismatch.getMessage());

            livePeer.set(expectedPeer);
            String verified = chickpkg.pkg.PackageService.verifyKeyExportTarget(client, cfg, state, optInOnly);
            check(expectedPeer.equals(verified), "verifyKeyExportTarget succeeds with pinned PeerID + --allow-remote-key-import");
        }
    }

    private static void checkNoSecrets(String msg, String pem, String bearer) {
        check(msg != null && !msg.contains("SECRET_KEY_MATERIAL_999") && !msg.contains(pem) && !msg.contains(bearer),
                "error message must never leak secrets: " + msg);
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("Assertion failed: " + msg);
    }

    @FunctionalInterface
    private interface ThrowingRunnable { void run() throws Exception; }

    private static IOException expectIOException(ThrowingRunnable r) {
        try {
            r.run();
        } catch (IOException e) {
            return e;
        } catch (Exception e) {
            throw new AssertionError("Expected IOException, got: " + e, e);
        }
        throw new AssertionError("Expected IOException but succeeded");
    }

    @FunctionalInterface
    private interface Handler { StubResponse handle(HttpRequest req); }

    private static final class StubHttpClient extends HttpClient {
        private final Handler handler;

        StubHttpClient(Handler handler) { this.handler = handler; }

        @Override public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }
        @Override public Optional<Duration> connectTimeout() { return Optional.of(Duration.ofSeconds(1)); }
        @Override public Redirect followRedirects() { return Redirect.NEVER; }
        @Override public Optional<ProxySelector> proxy() { return Optional.empty(); }
        @Override public SSLContext sslContext() { return null; }
        @Override public SSLParameters sslParameters() { return new SSLParameters(); }
        @Override public Optional<Authenticator> authenticator() { return Optional.empty(); }
        @Override public Version version() { return Version.HTTP_1_1; }
        @Override public Optional<Executor> executor() { return Optional.empty(); }

        @Override
        @SuppressWarnings("unchecked")
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) {
            return (HttpResponse<T>) handler.handle(request);
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) {
            return CompletableFuture.completedFuture(send(request, responseBodyHandler));
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler,
                HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
            return sendAsync(request, responseBodyHandler);
        }
    }

    private static final class StubResponse implements HttpResponse<String> {
        private final HttpRequest request;
        private final int status;
        private final String body;

        StubResponse(HttpRequest request, int status, String body) {
            this.request = request;
            this.status = status;
            this.body = body;
        }

        @Override public int statusCode() { return status; }
        @Override public HttpRequest request() { return request; }
        @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
        @Override public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (a, b) -> true); }
        @Override public String body() { return body; }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { return request.uri(); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }
}
