package com.tvpirate.backend.stream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.stereotype.Component;

/**
 * JDK HttpClient transport with manual redirects, a hard per-request deadline and a
 * response-body cap (validation hits signed CDN URLs that can be gigabytes).
 */
@Component
public class JdkProviderHttp implements ProviderHttp {

    private static final int MAX_REDIRECTS = 5;
    private static final Set<String> FORBIDDEN_HEADERS = Set.of(
            "connection", "content-length", "expect", "host", "upgrade",
            "transfer-encoding", "keep-alive", "proxy-connection", "te", "trailer");
    private static final Set<String> SENSITIVE_HEADERS = Set.of(
            "authorization", "cookie", "proxy-authorization");

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private static final ExecutorService BODY_READERS = Executors.newVirtualThreadPerTaskExecutor();

    private final PublicTargetGuard guard;

    public JdkProviderHttp(PublicTargetGuard guard) {
        this.guard = guard;
    }

    @Override
    public Response send(Request request) {
        String method = request.method() == null ? "GET" : request.method().toUpperCase();
        String url = request.url();
        String body = request.body();
        Duration timeout = request.timeout() == null ? Duration.ofSeconds(6) : request.timeout();
        long deadline = System.nanoTime() + timeout.toNanos();
        Map<String, String> outgoingHeaders = request.headers() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(request.headers());

        try {
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                URI uri = URI.create(url);
                guard.assertPublicTarget(url);
                HttpRequest.Builder builder = HttpRequest.newBuilder(uri);
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new ProviderHttpException("timeout");
                builder.timeout(Duration.ofNanos(remaining));
                boolean hasAcceptEncoding = false;
                for (Map.Entry<String, String> header : outgoingHeaders.entrySet()) {
                    if (header.getKey() == null || header.getValue() == null) continue;
                    if ("accept-encoding".equalsIgnoreCase(header.getKey())) hasAcceptEncoding = true;
                    if (FORBIDDEN_HEADERS.contains(header.getKey().toLowerCase(Locale.ROOT))) continue;
                    try {
                        builder.header(header.getKey(), header.getValue());
                    } catch (IllegalArgumentException ignored) {
                        // A hostile upstream header the JDK transport refuses: drop just that header.
                    }
                }
                if (!hasAcceptEncoding) builder.header("Accept-Encoding", "identity");
                HttpRequest.BodyPublisher publisher = body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
                builder.method(method, publisher);

                HttpResponse<InputStream> response = CLIENT.send(builder.build(),
                        HttpResponse.BodyHandlers.ofInputStream());
                int status = response.statusCode();
                String location = response.headers().firstValue("Location").orElse(null);
                if (isRedirect(status) && location != null) {
                    closeQuietly(response.body());
                    URI next = uri.resolve(location);
                    if (!sameOrigin(uri, next)) {
                        outgoingHeaders.keySet().removeIf(key ->
                                SENSITIVE_HEADERS.contains(key.toLowerCase(Locale.ROOT)));
                    }
                    url = next.toString();
                    if (status == 303 || ((status == 301 || status == 302) && !"GET".equals(method))) {
                        method = "GET";
                        body = null;
                    }
                    continue;
                }

                byte[] responseBody = readCapped(response.body(), request.maxBytes(), deadline);
                Map<String, List<String>> headers = new LinkedHashMap<>();
                response.headers().map().forEach((name, values) -> {
                    if (name != null) headers.put(name, List.copyOf(values));
                });
                return new Response(status, url, responseBody, headers);
            }
            throw new ProviderHttpException("too many redirects");
        } catch (ProviderHttpException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderHttpException("interrupted");
        } catch (IOException | IllegalArgumentException e) {
            throw new ProviderHttpException("request failed");
        }
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static boolean sameOrigin(URI first, URI second) {
        return effectivePort(first) == effectivePort(second)
                && String.valueOf(first.getHost()).equalsIgnoreCase(String.valueOf(second.getHost()))
                && String.valueOf(first.getScheme()).equalsIgnoreCase(String.valueOf(second.getScheme()));
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static byte[] readCapped(InputStream stream, int maxBytes, long deadline) {
        int cap = maxBytes > 0 ? maxBytes : Integer.MAX_VALUE;
        Future<byte[]> read = BODY_READERS.submit(() -> readUpTo(stream, cap));
        try {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new TimeoutException();
            return read.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            read.cancel(true);
            closeQuietly(stream);
            throw new ProviderHttpException("timeout");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            read.cancel(true);
            closeQuietly(stream);
            throw new ProviderHttpException("interrupted");
        } catch (ExecutionException e) {
            throw new ProviderHttpException("body read failed");
        }
    }

    private static byte[] readUpTo(InputStream stream, int cap) throws IOException {
        try (InputStream in = stream) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(cap, 8192));
            byte[] buffer = new byte[8192];
            int total = 0;
            while (total < cap) {
                int read = in.read(buffer, 0, Math.min(buffer.length, cap - total));
                if (read == -1) break;
                out.write(buffer, 0, read);
                total += read;
            }
            return out.toByteArray();
        }
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) return;
        try {
            stream.close();
        } catch (IOException ignored) {
        }
    }
}
