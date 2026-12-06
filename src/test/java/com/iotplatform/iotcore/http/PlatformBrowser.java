package com.iotplatform.iotcore.http;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PlatformBrowser implements AutoCloseable {
    private final HttpClient http;
    private final String driver;
    private final String session;

    PlatformBrowser(HttpClient http, int port, Path chromium) throws Exception {
        this.http = http;
        driver = "http://127.0.0.1:" + port;
        session = exchange("POST", "/session", Map.of("capabilities", Map.of("alwaysMatch", Map.of(
                "browserName", "chrome", "goog:chromeOptions", Map.of(
                        "binary", chromium.toString(), "args", List.of("--headless", "--disable-gpu", "--disable-background-networking", "--window-size=1440,1000"))))))
                .required("sessionId").asText();
    }

    void navigate(String uri) throws Exception {
        command("POST", "/url", Map.of("url", uri));
    }

    void click(String selector) throws Exception {
        command("POST", "/element/" + find(selector) + "/click", Map.of());
    }

    void fill(String selector, String text) throws Exception {
        var element = "/element/" + find(selector);
        command("POST", element + "/clear", Map.of());
        command("POST", element + "/value", Map.of("text", text));
    }

    void acceptAlert() throws Exception {
        command("POST", "/alert/accept", Map.of());
    }

    JsonNode script(String script) throws Exception {
        return command("POST", "/execute/sync", Map.of("script", script, "args", List.of()));
    }

    void await(String description, String script) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!script(script).asBoolean()) {
            assertTrue(System.nanoTime() < deadline, description);
            Thread.sleep(100);
        }
    }

    private String find(String selector) throws Exception {
        return command("POST", "/element", Map.of("using", "css selector", "value", selector))
                .required("element-6066-11e4-a52e-4f735466cecf").asText();
    }

    private JsonNode command(String method, String suffix, Map<String, ?> body) throws Exception {
        return exchange(method, "/session/" + session + suffix, body);
    }

    private JsonNode exchange(String method, String path, Map<String, ?> body) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(driver + path)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json").method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(Json.MAPPER.writeValueAsString(body))).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        JsonNode value = Json.MAPPER.readTree(response.body()).required("value");
        assertEquals(200, response.statusCode(), () -> value.path("error").asText() + ": " + value.path("message").asText());
        return value;
    }

    @Override
    public void close() throws Exception {
        command("DELETE", "", null);
    }
}
