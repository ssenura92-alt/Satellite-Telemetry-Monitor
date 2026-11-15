package com.satellite.api;

import com.satellite.server.SatelliteStateService;
import com.satellite.server.SatelliteManager;
import com.satellite.server.TelemetryLogger;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.result.MockMvcResultHandlers.*;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(classes = ApiApplication.class)
@AutoConfigureMockMvc
class ApiBehaviorTest {
    @Autowired MockMvc mvc;
    @Autowired SatelliteStateService state;
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path temporaryDirectory;
    private String previousLogsDirectory;

    @BeforeEach void useIsolatedLogs() {
        previousLogsDirectory = System.getProperty("satellite.logs.dir");
        System.setProperty("satellite.logs.dir", temporaryDirectory.toString());
    }

    @AfterEach void restoreLogs() {
        if (previousLogsDirectory == null) System.clearProperty("satellite.logs.dir");
        else System.setProperty("satellite.logs.dir", previousLogsDirectory);
    }

    @Test void exposesDashboardAndSatelliteAndHistory() throws Exception {
        state.register("SAT-01", "127.0.0.1:1");
        state.telemetry(new SatelliteStateService.TelemetrySample(Instant.now(), "SAT-01", 22, 80, 400, 7, 90));
        mvc.perform(get("/api/v1/dashboard")).andExpect(status().isOk()).andExpect(jsonPath("$.counts.registered").value(1));
        mvc.perform(get("/api/v1/satellites/SAT-01")).andExpect(status().isOk()).andExpect(jsonPath("$.satellite.id").value("SAT-01"));
        mvc.perform(get("/api/v1/satellites/MISSING")).andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("SATELLITE_NOT_FOUND"));
    }

    @Test void validatesConfigurationRequest() throws Exception {
        state.register("SAT-02", "127.0.0.1:2");
        mvc.perform(put("/api/v1/satellites/SAT-02/configuration").contentType(MediaType.APPLICATION_JSON)
                .content("{\"telemetryIntervalMs\":1,\"heartbeatIntervalMs\":2000,\"minimumTemperature\":80,\"maximumTemperature\":20,\"simulatedBatteryLevel\":101,\"simulatedSignalStrength\":80}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    }

    @Test void validatesManualTelemetryRangesWithoutInventingUnknownSatellites() throws Exception {
        String satelliteId = "SAT-97";
        state.register(satelliteId, "127.0.0.1:97");
        mvc.perform(post("/api/v1/satellites/" + satelliteId + "/telemetry/manual")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"temperature\":25,\"battery\":80,\"altitude\":100001,\"velocity\":7,\"signalStrength\":50}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        mvc.perform(post("/api/v1/satellites/SAT-98/telemetry/manual")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"temperature\":25,\"battery\":80,\"altitude\":400,\"velocity\":7,\"signalStrength\":50}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("SATELLITE_NOT_FOUND"));
        assertNull(state.getSatellite("SAT-98"));
    }

    @Test void exposesPausedStateAndRejectsManualReadingsUntilResume() throws Exception {
        String satelliteId = "SAT-PAUSED-" + java.util.UUID.randomUUID();
        state.register(satelliteId, "127.0.0.1:98");
        state.setTelemetryPaused(satelliteId, true);
        mvc.perform(get("/api/v1/satellites/" + satelliteId))
                .andExpect(status().isOk()).andExpect(jsonPath("$.satellite.telemetryPaused").value(true));
        mvc.perform(post("/api/v1/satellites/" + satelliteId + "/telemetry/manual")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"temperature\":25,\"battery\":80,\"altitude\":400,\"velocity\":7,\"signalStrength\":50}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("TELEMETRY_PAUSED"));
    }

    @Test void reportsPausedSatelliteWhenHeartbeatIsFreshAndTelemetryIsStale() throws Exception {
        String satelliteId = "SAT-PAUSED-STATUS-" + java.util.UUID.randomUUID();
        state.register(satelliteId, "127.0.0.1:paused-status");
        state.heartbeat(satelliteId);
        state.setTelemetryPaused(satelliteId, true);

        mvc.perform(get("/api/v1/satellites/" + satelliteId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.satellite.connected").value(true))
                .andExpect(jsonPath("$.satellite.online").value(false))
                .andExpect(jsonPath("$.satellite.telemetryFresh").value(false))
                .andExpect(jsonPath("$.satellite.heartbeatFresh").value(true))
                .andExpect(jsonPath("$.satellite.telemetryPaused").value(true))
                .andExpect(jsonPath("$.satellite.status").value("PAUSED"));
    }

    @Test void exposesHistoryAlertsCommandsAndStationAndSatelliteConfiguration() throws Exception {
        String historySatelliteId = "SAT-HISTORY-" + java.util.UUID.randomUUID();
        state.register(historySatelliteId, "127.0.0.1:5");
        state.telemetry(new SatelliteStateService.TelemetrySample(Instant.now(), historySatelliteId, 30, 90, 430, 7.5, 88));
        state.register("SAT-03", "127.0.0.1:3");
        state.register("SAT-04", "127.0.0.1:4");
        state.telemetry(new SatelliteStateService.TelemetrySample(Instant.now(), "SAT-04", 44, 70, 450, 6.5, 75));
        state.addAlert(new SatelliteStateService.Alert("a1", "SAT-03", "HIGH_TEMPERATURE", "WARNING", "Hot", "OPEN", Instant.now()));
        state.recordEvent(new SatelliteStateService.StationEvent("HEARTBEAT", "SAT-03", Instant.now(), "ok"));
        mvc.perform(get("/api/v1/satellites")).andExpect(status().isOk()).andExpect(jsonPath("$.satellites[0].id").exists());
        mvc.perform(get("/api/v1/satellites/" + historySatelliteId + "/telemetry")).andExpect(status().isOk())
                .andExpect(jsonPath("$.samples", hasSize(1))).andExpect(jsonPath("$.samples[0].satelliteId").value(historySatelliteId))
                .andExpect(jsonPath("$.samples[0].temperature").value(30));
        mvc.perform(get("/api/v1/telemetry/history").param("satelliteId", historySatelliteId)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/alerts").param("satelliteId", "SAT-03")).andExpect(status().isOk()).andExpect(jsonPath("$.alerts[0].id").value("a1"));
        mvc.perform(get("/api/v1/events").param("satelliteId", "SAT-03")).andExpect(status().isOk()).andExpect(jsonPath("$.events[0].type").value("HEARTBEAT"));
        mvc.perform(get("/api/v1/commands")).andExpect(status().isOk());
        var commandResult = mvc.perform(post("/api/v1/satellites/SAT-03/commands").contentType(MediaType.APPLICATION_JSON)
                .content("{\"command\":\"STATUS\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.command.status").value("FAILED"))
                .andExpect(jsonPath("$.command.error").value("No active TCP session is registered for SAT-03")).andReturn();
        String commandId = com.fasterxml.jackson.databind.json.JsonMapper.builder().build()
                .readTree(commandResult.getResponse().getContentAsString()).path("command").path("commandId").asText();
        mvc.perform(get("/api/v1/commands/" + commandId)).andExpect(status().isOk()).andExpect(jsonPath("$.command.command").value("STATUS"));
        mvc.perform(get("/api/v1/configuration")).andExpect(status().isOk()).andExpect(jsonPath("$.tcpPort").value(6000)).andExpect(jsonPath("$.udpPort").value(5001));
        mvc.perform(get("/api/v1/satellites/SAT-03/configuration")).andExpect(status().isOk()).andExpect(jsonPath("$.configuration.telemetryIntervalMs").value(1000));
        mvc.perform(put("/api/v1/configuration").contentType(MediaType.APPLICATION_JSON)
                .content("{\"stationId\":\"GS-EU-01\",\"location\":\"Darmstadt, DE\",\"tcpPort\":6000,\"udpPort\":5001,\"offlineTimeoutMs\":5000,\"defaultTelemetryIntervalMs\":1200,\"defaultHeartbeatIntervalMs\":2500}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.configuration.defaultTelemetryIntervalMs").value(1200));
    }

    @Test void telemetryHistoryEndpointReturnsCsvSamplesForOnlyTheRequestedSatellite() throws Exception {
        String satelliteId = "SAT-HISTORY-" + java.util.UUID.randomUUID();
        String otherId = "SAT-OTHER-" + java.util.UUID.randomUUID();
        String previousDirectory = System.getProperty("satellite.logs.dir");
        var temporaryDirectory = java.nio.file.Files.createTempDirectory("sat-telemetry-history-");
        try {
            System.setProperty("satellite.logs.dir", temporaryDirectory.toString());
            TelemetryLogger.logTelemetry(new SatelliteStateService.TelemetrySample(Instant.now(), satelliteId, 22, 80, 400, 7, 90));
            TelemetryLogger.logTelemetry(new SatelliteStateService.TelemetrySample(Instant.now().plusMillis(1), otherId, 99, 30, 500, 6, 40));
            mvc.perform(get("/api/v1/telemetry/history").param("satelliteId", satelliteId))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.satelliteId").value(satelliteId))
                    .andExpect(jsonPath("$.samples", hasSize(1))).andExpect(jsonPath("$.samples[0].temperature").value(22));
        } finally {
            if (previousDirectory == null) System.clearProperty("satellite.logs.dir");
            else System.setProperty("satellite.logs.dir", previousDirectory);
            try (var paths = java.nio.file.Files.walk(temporaryDirectory)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { java.nio.file.Files.deleteIfExists(path); } catch (java.io.IOException ignored) { }
                });
            }
        }
    }

    @Test void disconnectedCommandTargetReturnsAnActionableApiError() throws Exception {
        String satelliteId = "SAT-DISCONNECTED-" + java.util.UUID.randomUUID();
        state.register(satelliteId, "127.0.0.1:4");
        state.disconnected(satelliteId);
        mvc.perform(post("/api/v1/satellites/" + satelliteId + "/commands").contentType(MediaType.APPLICATION_JSON)
                .content("{\"command\":\"STATUS\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("SATELLITE_DISCONNECTED"))
                .andExpect(jsonPath("$.error.message").value("Satellite is not connected"));
    }

    @Test void opensSseStream() throws Exception {
        mvc.perform(get("/api/v1/stream").accept(MediaType.TEXT_EVENT_STREAM)).andExpect(request().asyncStarted());
    }

    @Test void sseDisconnectDoesNotReturnJsonWithEventStreamContentType() {
        var request = new MockHttpServletRequest("GET", "/api/v1/stream");
        request.addHeader("Accept", "*/*");
        var response = new ApiExceptionHandler().unexpected(new IllegalStateException("stream closed"), request);
        assertEquals(200, response.getStatusCode().value());
        assertNull(response.getBody());
    }

    @Test void commandHistoryKeepsOneRecordAsStatusChanges() throws Exception {
        String satelliteId = "SAT-HISTORY-" + java.util.UUID.randomUUID();
        String commandId = java.util.UUID.randomUUID().toString();
        state.recordCommand(new SatelliteStateService.CommandRecord(commandId, satelliteId, "STATUS", "PENDING", null, Instant.now(), null, null));
        mvc.perform(get("/api/v1/commands").param("satelliteId", satelliteId))
                .andExpect(status().isOk()).andExpect(jsonPath("$.commands", hasSize(1)))
                .andExpect(jsonPath("$.commands[0].status").value("PENDING"));

        state.recordCommand(new SatelliteStateService.CommandRecord(commandId, satelliteId, "STATUS", "ACKNOWLEDGED", "SUCCESS", Instant.now(), Instant.now(), null));
        mvc.perform(get("/api/v1/commands").param("satelliteId", satelliteId))
                .andExpect(status().isOk()).andExpect(jsonPath("$.commands", hasSize(1)))
                .andExpect(jsonPath("$.commands[0].status").value("ACKNOWLEDGED"));
    }

    @Test void dashboardActiveAlertCountExcludesResolvedAlertHistory() throws Exception {
        String satelliteId = "SAT-ALERT-COUNT-" + java.util.UUID.randomUUID();
        state.register(satelliteId, "127.0.0.1:alert-count");
        long initialOpenAlerts = state.getAlerts(null, null, null, null).stream()
                .filter(alert -> "OPEN".equalsIgnoreCase(alert.status())).count();
        state.addAlertIfInactive("TEMPERATURE_OUT_OF_RANGE", new SatelliteStateService.Alert(
                java.util.UUID.randomUUID().toString(), satelliteId, "TEMPERATURE_OUT_OF_RANGE", "WARNING",
                "Temperature outside configured range", "OPEN", Instant.now()));

        mvc.perform(get("/api/v1/dashboard"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.counts.activeAlerts").value(initialOpenAlerts + 1));

        state.clearAlertCondition(satelliteId, "TEMPERATURE_OUT_OF_RANGE");

        mvc.perform(get("/api/v1/dashboard"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.counts.activeAlerts").value(initialOpenAlerts));
        assertEquals("RESOLVED", state.getAlerts(satelliteId, null, null, null).getFirst().status());
    }

    @Test void deduplicatesCsvAndInMemoryAlertsAndEvents() throws Exception {
        String satelliteId = "SAT-DEDUP-" + java.util.UUID.randomUUID();
        String previousDirectory = System.getProperty("satellite.logs.dir");
        SatelliteStateService previousState = SatelliteManager.getDefaultStateService();
        var temporaryDirectory = java.nio.file.Files.createTempDirectory("sat-api-history-");
        try {
            System.setProperty("satellite.logs.dir", temporaryDirectory.toString());
            SatelliteManager.setDefaultStateService(state);
            for (int i = 0; i < 2; i++) {
                String eventId = TelemetryLogger.logEvent(satelliteId, "HIGH_TEMPERATURE");
                state.addAlert(new SatelliteStateService.Alert(eventId, satelliteId, "TEMPERATURE_OUT_OF_RANGE", "WARNING", "Hot", "OPEN", Instant.now()));
                Thread.sleep(2);
            }

            mvc.perform(get("/api/v1/events").param("satelliteId", satelliteId))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.events", hasSize(2)))
                    .andExpect(jsonPath("$.events[0].eventId").exists());
            mvc.perform(get("/api/v1/alerts").param("satelliteId", satelliteId))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.alerts", hasSize(2)));
            assertEquals(2, TelemetryLogger.readCsv("events.csv", 10).size());
            assertTrue(TelemetryLogger.readCsv("events.csv", 10).stream().allMatch(row -> row.length == 3));
        } finally {
            if (previousDirectory == null) System.clearProperty("satellite.logs.dir");
            else System.setProperty("satellite.logs.dir", previousDirectory);
            SatelliteManager.setDefaultStateService(previousState);
            try (var paths = java.nio.file.Files.walk(temporaryDirectory)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { java.nio.file.Files.deleteIfExists(path); } catch (java.io.IOException ignored) { }
                });
            }
        }
    }

    @Test void clearAlertsRemovesFeedEntriesButPreservesEventsAndTelemetryHistory() throws Exception {
        String satelliteId = "SAT-CLEAR-" + java.util.UUID.randomUUID();
        String previousDirectory = System.getProperty("satellite.logs.dir");
        var temporaryDirectory = java.nio.file.Files.createTempDirectory("sat-api-clear-alerts-");
        try {
            System.setProperty("satellite.logs.dir", temporaryDirectory.toString());
            state.register(satelliteId, "127.0.0.1:clear");
            Instant eventTime = Instant.now();
            String eventId = TelemetryLogger.logEvent(state, satelliteId, "HIGH_TEMPERATURE", eventTime);
            state.addAlert(new SatelliteStateService.Alert(eventId, satelliteId, "TEMPERATURE_OUT_OF_RANGE",
                    "WARNING", "Temperature outside configured range", "OPEN", eventTime));
            var sample = new SatelliteStateService.TelemetrySample(eventTime, satelliteId, 82, 80, 400, 7, 90);
            state.telemetry(sample);
            TelemetryLogger.logTelemetry(sample);

            mvc.perform(get("/api/v1/alerts").param("satelliteId", satelliteId))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.alerts", hasSize(1)));
            mvc.perform(delete("/api/v1/alerts"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.cleared").value(true))
                    .andExpect(jsonPath("$.clearedAt").exists());

            mvc.perform(get("/api/v1/alerts").param("satelliteId", satelliteId))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.alerts", hasSize(0)));
            mvc.perform(get("/api/v1/dashboard"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.counts.activeAlerts").value(0));
            var eventHistory = mvc.perform(get("/api/v1/events").param("satelliteId", satelliteId))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            var eventTypes = com.fasterxml.jackson.databind.json.JsonMapper.builder().build()
                    .readTree(eventHistory).path("events").findValuesAsText("type");
            assertTrue(eventTypes.contains("alert"), () -> "API events omitted the preserved alert history: " + eventHistory);
            mvc.perform(get("/api/v1/telemetry/history").param("satelliteId", satelliteId))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.samples", hasSize(1)))
                    .andExpect(jsonPath("$.samples[0].temperature").value(82));
            assertEquals(1, TelemetryLogger.readCsv("events.csv", 20,
                    row -> row.length >= 3 && satelliteId.equals(row[1]) && "HIGH_TEMPERATURE".equals(row[2])).size());
            assertEquals(1, TelemetryLogger.readCsv("telemetry.csv", 20,
                    row -> row.length >= 7 && satelliteId.equals(row[1])).size());
        } finally {
            if (previousDirectory == null) System.clearProperty("satellite.logs.dir");
            else System.setProperty("satellite.logs.dir", previousDirectory);
            try (var paths = java.nio.file.Files.walk(temporaryDirectory)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { java.nio.file.Files.deleteIfExists(path); } catch (java.io.IOException ignored) { }
                });
            }
        }
    }
}
