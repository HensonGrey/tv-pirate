package com.tvpirate.backend.stream;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Tiny HTTP boundary for the source providers. Production uses {@link JdkProviderHttp};
 * the fixture tests replace it with an in-memory fake, so no test opens a socket.
 */
public interface ProviderHttp {

    Response send(Request request);

    record Request(String method, String url, Map<String, String> headers, String body,
                   Duration timeout, int maxBytes) {
    }

    record Response(int status, String finalUrl, byte[] body, Map<String, List<String>> headers) {

        public boolean ok() {
            return status >= 200 && status < 300;
        }

        public String header(String name) {
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)
                        && entry.getValue() != null && !entry.getValue().isEmpty()) {
                    return entry.getValue().get(0);
                }
            }
            return null;
        }

        public String text() {
            return new String(body, java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    /** Transport failure; deliberately carries no URL because providers use signed URLs. */
    class ProviderHttpException extends RuntimeException {
        public ProviderHttpException(String message) {
            super(message);
        }
    }
}
