package com.tvpirate.backend.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.sun.net.httpserver.HttpServer;

/** Transport-level guardrails: forbidden headers, cross-origin redirect auth, SSRF checks. */
class JdkProviderHttpTest {

    private static PublicTargetGuard allowLoopback() {
        return new PublicTargetGuard() {
            @Override
            public void assertPublicTarget(String rawUrl) {
            }
        };
    }

    @Test
    void forbiddenUpstreamHeadersAreSkippedInsteadOfFailingTheWholeRequest() throws Exception {
        HttpServer server = server(exchange -> {
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            JdkProviderHttp http = new JdkProviderHttp(allowLoopback());
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Host", "evil.example");
            headers.put("Connection", "close");
            headers.put("X-Test", "kept");
            ProviderHttp.Response response = http.send(new ProviderHttp.Request(
                    "GET", "http://127.0.0.1:" + server.getAddress().getPort() + "/x",
                    headers, null, Duration.ofSeconds(5), 1000));

            assertThat(response.status()).isEqualTo(200);
            assertThat(response.text()).isEqualTo("ok");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void crossOriginRedirectDropsAuthorizationAndCookieButKeepsOtherHeaders() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>("sentinel");
        AtomicReference<String> cookie = new AtomicReference<>("sentinel");
        AtomicReference<String> testHeader = new AtomicReference<>();
        HttpServer target = server(exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            cookie.set(exchange.getRequestHeaders().getFirst("Cookie"));
            testHeader.set(exchange.getRequestHeaders().getFirst("X-Test"));
            byte[] body = "final".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        target.start();
        HttpServer front = server(exchange -> {
            exchange.getResponseHeaders().set("Location",
                    "http://127.0.0.1:" + target.getAddress().getPort() + "/final");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        front.start();
        try {
            JdkProviderHttp http = new JdkProviderHttp(allowLoopback());
            Map<String, String> headers = Map.of(
                    "Authorization", "Bearer secret",
                    "Cookie", "session=secret",
                    "X-Test", "kept");
            ProviderHttp.Response response = http.send(new ProviderHttp.Request(
                    "GET", "http://127.0.0.1:" + front.getAddress().getPort() + "/start",
                    headers, null, Duration.ofSeconds(5), 1000));

            assertThat(response.status()).isEqualTo(200);
            assertThat(response.text()).isEqualTo("final");
            assertThat(authorization.get()).isNull();
            assertThat(cookie.get()).isNull();
            assertThat(testHeader.get()).isEqualTo("kept");
        } finally {
            front.stop(0);
            target.stop(0);
        }
    }

    @Test
    void aRedirectTargetIsCheckedByTheGuardBeforeItIsFetched() throws Exception {
        AtomicInteger targetHits = new AtomicInteger();
        AtomicInteger guardCalls = new AtomicInteger();
        HttpServer target = server(exchange -> {
            targetHits.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        target.start();
        HttpServer front = server(exchange -> {
            exchange.getResponseHeaders().set("Location",
                    "http://127.0.0.1:" + target.getAddress().getPort() + "/blocked");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        front.start();
        try {
            PublicTargetGuard guard = new PublicTargetGuard() {
                @Override
                public void assertPublicTarget(String rawUrl) {
                    guardCalls.incrementAndGet();
                    if (rawUrl.endsWith("/blocked")) {
                        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "blocked target");
                    }
                }
            };
            JdkProviderHttp http = new JdkProviderHttp(guard);

            assertThatThrownBy(() -> http.send(new ProviderHttp.Request(
                    "GET", "http://127.0.0.1:" + front.getAddress().getPort() + "/start",
                    Map.of(), null, Duration.ofSeconds(5), 1000)))
                    .isInstanceOf(ResponseStatusException.class);
            assertThat(guardCalls.get()).isEqualTo(2);
            assertThat(targetHits.get()).isZero();
        } finally {
            front.stop(0);
            target.stop(0);
        }
    }

    private static HttpServer server(com.sun.net.httpserver.HttpHandler handler) throws Exception {
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", handler);
        return server;
    }
}
