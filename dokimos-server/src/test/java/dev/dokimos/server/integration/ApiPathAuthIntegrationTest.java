package dev.dokimos.server.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

/** The filter must see the same path as the controllers, however the request spells it. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestPropertySource(properties = {"dokimos.api-key=secret", "server.servlet.context-path=/app"})
class ApiPathAuthIntegrationTest {

    @LocalServerPort
    private int port;

    @ParameterizedTest
    @ValueSource(
            strings = {
                "/api/v1/api-keys",
                "/%61pi/v1/api-keys",
                "/api/v%31/api-keys",
                "/api;a/v1/api-keys",
                "/api/v1;a=b/api-keys",
                "/api/v1/%61pi-keys",
                "/api/v1/api-keys;a",
            })
    void everySpellingNeedsAnAdmin(String path) throws Exception {
        assertThat(send("POST", path)).isEqualTo(401);
        assertThat(send("GET", path)).isEqualTo(403);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/datasets", "/%61pi/v1/datasets", "/api;a/v1/datasets"})
    void everySpellingOfAWriteNeedsAKey(String path) throws Exception {
        assertThat(send("POST", path)).isEqualTo(401);
        assertThat(send("GET", path)).isEqualTo(200);
    }

    private int send(String method, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/app" + path))
                .header("Content-Type", "application/json")
                .method(method, BodyPublishers.ofString("{\"name\":\"x\",\"role\":\"ADMIN\"}"))
                .build();
        HttpResponse<Void> response = HttpClient.newHttpClient().send(request, BodyHandlers.discarding());
        return response.statusCode();
    }
}
