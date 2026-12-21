package io.github.aiops.workbench;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.web.server.LocalServerPort;

import static org.junit.jupiter.api.Assertions.assertEquals;

abstract class HttpContract {
    @LocalServerPort
    private int port;

    @ParameterizedTest
    @ValueSource(strings = {"/actuator", "/actuator/env", "/actuator/health",
            "/actuator/health/readiness/db", "/actuator/health/cache/redis",
            "/login", "/api/private", "/api/demo/desk", "/history/JP/1?role=ADMIN", "/search", "/todo"})
    void deniesUnlistedPaths(String path) throws Exception {
        assertEquals(403, request("GET", path).statusCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/actuator/health/liveness", "/actuator/health/readiness", "/actuator/health/cache"})
    void deniesWritesToPublicPaths(String path) throws Exception {
        assertEquals(403, request("POST", path).statusCode());
    }

    void assertProbe(String group, int httpStatus, String status) throws Exception {
        var response = request("GET", "/actuator/health/" + group);
        assertEquals(httpStatus, response.statusCode(), group);
        assertEquals("{\"status\":\"" + status + "\"}", response.body(), group);
    }

    HttpResponse<String> request(String method, String path) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .timeout(Duration.ofSeconds(8))
                .build();
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }
}
