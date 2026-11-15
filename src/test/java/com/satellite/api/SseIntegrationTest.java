package com.satellite.api;

import com.satellite.server.SatelliteStateService;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(classes = ApiApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SseIntegrationTest {
    @LocalServerPort int port;
    @Autowired SatelliteStateService state;
    @TempDir Path temporaryDirectory;
    private String previousLogsDirectory;

    @BeforeEach void useIsolatedLogs() {
        previousLogsDirectory = System.getProperty("satellite.logs.dir");
        System.setProperty("satellite.logs.dir", temporaryDirectory.toString());
    }

    @AfterEach void restoreLogs() {
        if (previousLogsDirectory == null) System.clearProperty("satellite.logs.dir");
        else System.setProperty("satellite.logs.dir", previousLogsDirectory);
    }

    @Test void streamsLiveTelemetryToConnectedClient() throws Exception {
        state.register("SAT-SSE", "test-client");
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/stream"))
                .header("Accept", "text/event-stream").timeout(Duration.ofSeconds(3)).GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("content-type").orElse("").startsWith("text/event-stream"));
        try (var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            var firstEvent = CompletableFuture.supplyAsync(() -> readEvent(reader));
            String initial = firstEvent.get(2, TimeUnit.SECONDS);
            assertTrue(initial.contains("event:connected"), initial);
            state.telemetry(new SatelliteStateService.TelemetrySample(Instant.now(), "SAT-SSE", 21, 90, 420, 7.4, 92));
            String event = "";
            for (int i = 0; i < 3 && !event.contains("event:telemetry"); i++) {
                event += CompletableFuture.supplyAsync(() -> readEvent(reader)).get(2, TimeUnit.SECONDS);
            }
            assertTrue(event.contains("event:telemetry"));
            assertTrue(event.contains("SAT-SSE"));
            var keepAlive = CompletableFuture.supplyAsync(() -> readEvent(reader));
            assertTrue(keepAlive.get(12, TimeUnit.SECONDS).contains("keep-alive"));
        } finally {
            response.body().close();
        }
        state.telemetry(new SatelliteStateService.TelemetrySample(Instant.now(), "SAT-SSE", 22, 89, 420, 7.4, 91));
    }

    @Test void streamsPausedStateForTheSelectedSatellite() throws Exception {
        String satelliteId = "SAT-PAUSE-" + java.util.UUID.randomUUID();
        state.register(satelliteId, "test-client");
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/stream"))
                .header("Accept", "text/event-stream").timeout(Duration.ofSeconds(3)).GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());
        try (var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            assertTrue(CompletableFuture.supplyAsync(() -> readEvent(reader)).get(2, TimeUnit.SECONDS).contains("event:connected"));
            state.setTelemetryPaused(satelliteId, true);
            String event = "";
            for (int i = 0; i < 3 && !event.contains("telemetryPaused"); i++)
                event += CompletableFuture.supplyAsync(() -> readEvent(reader)).get(2, TimeUnit.SECONDS);
            assertTrue(event.contains("event:satellite"), event);
            assertTrue(event.contains("\"telemetryPaused\":true"), event);
            assertTrue(event.contains(satelliteId), event);
        } finally {
            state.disconnected(satelliteId);
            response.body().close();
        }
    }

    @Test void streamsAlertFeedClearWithoutRemovingEventHistory() throws Exception {
        String previousDirectory = System.getProperty("satellite.logs.dir");
        var temporaryDirectory = java.nio.file.Files.createTempDirectory("sat-sse-alert-clear-");
        System.setProperty("satellite.logs.dir", temporaryDirectory.toString());
        String satelliteId = "SAT-ALERT-SSE-" + java.util.UUID.randomUUID();
        state.register(satelliteId, "test-client");
        String alertId = java.util.UUID.randomUUID().toString();
        state.addAlert(new SatelliteStateService.Alert(alertId, satelliteId, "TEMPERATURE_OUT_OF_RANGE",
                "WARNING", "Temperature outside configured range", "OPEN", Instant.now()));
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/stream"))
                .header("Accept", "text/event-stream").timeout(Duration.ofSeconds(3)).GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try {
            assertEquals(200, response.statusCode());
            try (var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                assertTrue(CompletableFuture.supplyAsync(() -> readEvent(reader)).get(2, TimeUnit.SECONDS).contains("event:connected"));
                state.clearAlerts();
                String event = CompletableFuture.supplyAsync(() -> readEvent(reader)).get(3, TimeUnit.SECONDS);
                assertTrue(event.contains("event:alerts-cleared"), event);
                assertTrue(event.contains("alerts-cleared"), event);
                assertTrue(state.getAlerts(satelliteId, null, null, null).isEmpty());
                assertTrue(state.getEvents(satelliteId, null, null).stream().anyMatch(record -> "alert".equals(record.type())));
            }
        } finally {
            response.body().close();
            if (previousDirectory == null) System.clearProperty("satellite.logs.dir");
            else System.setProperty("satellite.logs.dir", previousDirectory);
            try (var paths = java.nio.file.Files.walk(temporaryDirectory)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { java.nio.file.Files.deleteIfExists(path); } catch (java.io.IOException ignored) { }
                });
            }
        }
    }

    private static String readEvent(BufferedReader reader) {
        try {
            var result = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) return result.toString();
                result.append(line).append('\n');
            }
            return result.toString();
        } catch (Exception e) { throw new RuntimeException(e); }
    }
}
