package com.tvpirate.backend.stream;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/** In-memory ProviderHttp used by the fixture tests: records requests, never opens a socket. */
final class FakeProviderHttp implements ProviderHttp {

    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final Function<Request, Response> handler;

    FakeProviderHttp(Function<Request, Response> handler) {
        this.handler = handler;
    }

    @Override
    public Response send(Request request) {
        requests.add(request);
        Response response = handler.apply(request);
        if (response == null) {
            throw new ProviderHttpException("no fixture response");
        }
        return response;
    }

    List<Request> requests() {
        return new ArrayList<>(requests);
    }

    Request requestMatching(String fragment) {
        return requests.stream()
                .filter(request -> request.url().contains(fragment))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no request containing " + fragment));
    }

    int count(String fragment) {
        return (int) requests.stream().filter(request -> request.url().contains(fragment)).count();
    }

    static Response text(int status, String body) {
        return text(status, body, Map.of());
    }

    static Response text(int status, String body, Map<String, String> headers) {
        Map<String, List<String>> responseHeaders = new java.util.LinkedHashMap<>();
        responseHeaders.put("content-type", List.of("application/json; charset=utf-8"));
        headers.forEach((key, value) -> responseHeaders.put(key, List.of(value)));
        return new Response(status, "https://fixture.example/response", body.getBytes(StandardCharsets.UTF_8),
                responseHeaders);
    }

    static Response textAt(int status, String body, String finalUrl) {
        Map<String, List<String>> responseHeaders = new java.util.LinkedHashMap<>();
        responseHeaders.put("content-type", List.of("application/vnd.apple.mpegurl"));
        return new Response(status, finalUrl, body.getBytes(StandardCharsets.UTF_8), responseHeaders);
    }

    static Response bytesAt(int status, byte[] body, String contentType, String finalUrl) {
        Map<String, List<String>> headers = new java.util.LinkedHashMap<>();
        if (contentType != null) headers.put("content-type", List.of(contentType));
        return new Response(status, finalUrl, body, headers);
    }

    static Response bytes(int status, byte[] body, String contentType) {
        Map<String, List<String>> headers = new java.util.LinkedHashMap<>();
        if (contentType != null) headers.put("content-type", List.of(contentType));
        return new Response(status, "https://fixture.example/media", body, headers);
    }

    static Response bytes(int status, byte[] body, String contentType, String finalUrl) {
        Map<String, List<String>> headers = new java.util.LinkedHashMap<>();
        if (contentType != null) headers.put("content-type", List.of(contentType));
        return new Response(status, finalUrl, body, headers);
    }
}
