package com.satellite.server;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SatelliteStateServiceTest {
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

    @Test void registrationWaitsForTelemetryAndHeartbeatBeforeMarkingOnline() {
        var state = new SatelliteStateService();
        state.register("SAT-01", "127.0.0.1:1234");
        var registered = state.getSatellite("SAT-01");
        assertTrue(registered.connected());
        assertFalse(registered.online());
        assertEquals("OFFLINE", registered.status());
        assertFalse(registered.telemetryFresh());
        assertFalse(registered.heartbeatFresh());

        state.heartbeat("SAT-01");
        var heartbeatOnly = state.getSatellite("SAT-01");
        assertEquals("DEGRADED", heartbeatOnly.status());
        assertTrue(heartbeatOnly.heartbeatFresh());
        assertFalse(heartbeatOnly.telemetryFresh());

        var sample = new SatelliteStateService.TelemetrySample(Instant.now(), "SAT-01", 25, 80, 400, 7, 90);
        state.telemetry(sample);
        var online = state.getSatellite("SAT-01");
        assertTrue(online.online());
        assertEquals("ONLINE", online.status());
        assertEquals(sample, online.latestTelemetry());
        assertEquals(1, state.getTelemetry("SAT-01", null, null, null, 10).size());
        assertTrue(state.getEvents("SAT-01", null, null).stream().noneMatch(event ->
                event.type().equals("heartbeat") || event.type().equals("telemetry")));
    }

    @Test void packetsForUnregisteredSatellitesNeverCreateDashboardRows() {
        var state = new SatelliteStateService();
        state.heartbeat("SAT-99");
        state.telemetry(new SatelliteStateService.TelemetrySample(Instant.now(), "SAT-99", 20, 90, 400, 7, 80));
        state.addAlert(new SatelliteStateService.Alert("alert-1", "SAT-99", "TEST", "INFO", "test", "OPEN", Instant.now()));
        assertNull(state.getSatellite("SAT-99"));
        assertEquals(0, state.registeredCount());
    }

    @Test void telemetryAndHeartbeatTimeoutsAreTrackedIndependentlyAndAlertOnce() {
        String previousDirectory = System.getProperty("satellite.logs.dir");
        SatelliteStateService previousState = SatelliteManager.getDefaultStateService();
        System.setProperty("satellite.logs.dir", temporaryDirectory.toString());
        var state = new SatelliteStateService();
        state.setOfflineTimeout(100);
        SatelliteManager.setDefaultStateService(state);
        try {
            state.register("SAT-02", "host");
            Instant start = Instant.now();
            state.heartbeat("SAT-02", start);
            state.telemetry(new SatelliteStateService.TelemetrySample(start, "SAT-02", 22, 80, 400, 7, 50));
            Instant heartbeatRenewed = start.plusMillis(150);
            state.heartbeat("SAT-02", heartbeatRenewed);
            var telemetryStale = state.getSatellite("SAT-02", heartbeatRenewed);
            assertTrue(telemetryStale.heartbeatFresh());
            assertFalse(telemetryStale.telemetryFresh());
            assertEquals("DEGRADED", telemetryStale.status());

            Instant telemetryRenewed = start.plusMillis(250);
            state.telemetry(new SatelliteStateService.TelemetrySample(telemetryRenewed, "SAT-02", 22, 80, 400, 7, 50));
            var heartbeatStale = state.getSatellite("SAT-02", telemetryRenewed);
            assertFalse(heartbeatStale.heartbeatFresh());
            assertTrue(heartbeatStale.telemetryFresh());
            assertEquals("DEGRADED", heartbeatStale.status());

            Instant bothStale = start.plusMillis(351);
            var transitions = state.refreshLiveness(bothStale);
            assertTrue(transitions.stream().anyMatch(t -> t.satelliteId().equals("SAT-02") && t.status().equals("OFFLINE")));
            assertEquals("OFFLINE", state.getSatellite("SAT-02", bothStale).status());
            assertEquals(1, state.getAlerts("SAT-02", "CRITICAL", null, null).size());
            assertTrue(state.refreshLiveness(bothStale.plusMillis(10)).isEmpty());
            assertEquals(1, state.getAlerts("SAT-02", "CRITICAL", null, null).size());
            state.heartbeat("SAT-02", bothStale.plusMillis(20));
            assertEquals("RESOLVED", state.getAlerts("SAT-02", "CRITICAL", null, null).getFirst().status());
        } finally {
            SatelliteManager.setDefaultStateService(previousState);
            if (previousDirectory == null) System.clearProperty("satellite.logs.dir");
            else System.setProperty("satellite.logs.dir", previousDirectory);
        }
    }

    @Test void disconnectAndReconnectPreserveSatelliteHistoryAndConfiguration() {
        String previousDirectory = System.getProperty("satellite.logs.dir");
        SatelliteStateService previousState = SatelliteManager.getDefaultStateService();
        System.setProperty("satellite.logs.dir", temporaryDirectory.toString());
        var state = new SatelliteStateService();
        SatelliteManager.setDefaultStateService(state);
        try {
            state.register("SAT-03", "first-peer");
            state.heartbeat("SAT-03");
            var sample = new SatelliteStateService.TelemetrySample(Instant.now(), "SAT-03", 30, 75, 420, 7.2, 60);
            state.telemetry(sample);
            var config = new SatelliteStateService.SatelliteConfiguration(1200, 2400, -10, 60, 75, 60, "SIMULATION");
            state.setSatelliteConfiguration("SAT-03", config);

            state.disconnected("SAT-03");
            var offline = state.getSatellite("SAT-03");
            assertFalse(offline.connected());
            assertEquals("OFFLINE", offline.status());
            assertEquals(sample, offline.latestTelemetry());

            state.register("SAT-03", "second-peer");
            var reconnected = state.getSatellite("SAT-03");
            assertTrue(reconnected.connected());
            assertEquals("second-peer", reconnected.remoteAddress());
            assertEquals(sample, reconnected.latestTelemetry());
            assertEquals(config, reconnected.configuration());
        } finally {
            SatelliteManager.setDefaultStateService(previousState);
            if (previousDirectory == null) System.clearProperty("satellite.logs.dir");
            else System.setProperty("satellite.logs.dir", previousDirectory);
        }
    }

    @Test void pausedSatelliteWithFreshHeartbeatIsPausedRatherThanOffline() {
        var state = new SatelliteStateService();
        state.register("SAT-12", "127.0.0.1:12");
        Instant now = Instant.now();
        state.heartbeat("SAT-12", now);
        state.setTelemetryPaused("SAT-12", true);

        var paused = state.getSatellite("SAT-12", now.plusMillis(100));
        assertTrue(paused.connected());
        assertTrue(paused.heartbeatFresh());
        assertFalse(paused.telemetryFresh());
        assertFalse(paused.online());
        assertEquals("PAUSED", paused.status());

        state.setTelemetryPaused("SAT-12", false);
        assertEquals("DEGRADED", state.getSatellite("SAT-12", now.plusMillis(100)).status());
    }

    @Test void recoveryStateRemainsDistinctFromOfflineUntilFreshLivenessReturns() {
        var state = new SatelliteStateService();
        state.register("SAT-14", "127.0.0.1:14");
        state.setRecovering("SAT-14", true);

        var recoveringOffline = state.getSatellite("SAT-14");
        assertTrue(recoveringOffline.connected());
        assertEquals("OFFLINE", recoveringOffline.status());
        assertTrue(recoveringOffline.recovering());

        Instant now = Instant.now();
        state.heartbeat("SAT-14", now);
        state.telemetry(new SatelliteStateService.TelemetrySample(now, "SAT-14", 25, 80, 400, 7, 75));
        state.setRecovering("SAT-14", false);

        var recovered = state.getSatellite("SAT-14");
        assertEquals("ONLINE", recovered.status());
        assertFalse(recovered.recovering());
    }

    @Test void disconnectDoesNotFalselyClearTheAcknowledgedPausedState() {
        var state = new SatelliteStateService();
        state.register("SAT-13", "127.0.0.1:13");
        state.heartbeat("SAT-13");
        state.setTelemetryPaused("SAT-13", true);

        state.disconnected("SAT-13");

        assertTrue(state.getSatellite("SAT-13").telemetryPaused());
        assertEquals("OFFLINE", state.getSatellite("SAT-13").status());
    }

    @Test void boundsRepeatedAlertHistory() {
        String previousDirectory = System.getProperty("satellite.logs.dir");
        System.setProperty("satellite.logs.dir", temporaryDirectory.toString());
        var state = new SatelliteStateService();
        try {
            state.register("SAT-04", "host");
            for (int i = 0; i < 600; i++) {
                var alert = new SatelliteStateService.Alert("alert-" + i, "SAT-04", "LOW_BATTERY", "WARNING", "low", "OPEN", Instant.now());
                assertTrue(state.addAlertIfInactive("LOW_BATTERY", alert));
                assertFalse(state.addAlertIfInactive("LOW_BATTERY",
                        new SatelliteStateService.Alert("duplicate-" + i, "SAT-04", "LOW_BATTERY", "WARNING", "low", "OPEN", Instant.now())));
                state.clearAlertCondition("SAT-04", "LOW_BATTERY");
            }
            assertEquals(500, state.getAlerts("SAT-04", null, null, null).size());
        } finally {
            if (previousDirectory == null) System.clearProperty("satellite.logs.dir");
            else System.setProperty("satellite.logs.dir", previousDirectory);
        }
    }

    @Test void parameterAlertsResolveWhenTelemetryReturnsToRangeAndCanRaiseAgain() {
        String previousDirectory = System.getProperty("satellite.logs.dir");
        SatelliteStateService previousState = SatelliteManager.getDefaultStateService();
        System.setProperty("satellite.logs.dir", temporaryDirectory.toString());
        var state = new SatelliteStateService();
        SatelliteManager.setDefaultStateService(state);
        TelemetryProcessor.setStateService(state);
        AlertManager.setStateService(state);
        try {
            state.register("SAT-06", "host");
            AlertManager.checkAlerts("SAT-06", 75, 10);
            assertEquals(2, state.getAlerts("SAT-06", null, null, null).size());
            assertTrue(state.getAlerts("SAT-06", null, null, null).stream().allMatch(alert -> "OPEN".equals(alert.status())));

            AlertManager.checkAlerts("SAT-06", 25, 80);
            assertEquals(2, state.getAlerts("SAT-06", null, null, null).size());
            assertTrue(state.getAlerts("SAT-06", null, null, null).stream().allMatch(alert -> "RESOLVED".equals(alert.status())));
            assertEquals(1, TelemetryLogger.readCsv("events.csv", 20).stream().filter(row -> row[2].equals("ALERT_RESOLVED_TEMPERATURE_OUT_OF_RANGE")).count());
            assertEquals(1, TelemetryLogger.readCsv("events.csv", 20).stream().filter(row -> row[2].equals("ALERT_RESOLVED_LOW_BATTERY")).count());

            AlertManager.checkAlerts("SAT-06", 75, 10);
            assertEquals(4, state.getAlerts("SAT-06", null, null, null).size());
            assertEquals(2, state.getAlerts("SAT-06", null, null, null).stream().filter(alert -> "OPEN".equals(alert.status())).count());
        } finally {
            TelemetryProcessor.setStateService(previousState);
            AlertManager.setStateService(previousState);
            SatelliteManager.setDefaultStateService(previousState);
            if (previousDirectory == null) System.clearProperty("satellite.logs.dir");
            else System.setProperty("satellite.logs.dir", previousDirectory);
        }
    }

    @Test void publishesEventsAndSupportsConcurrentSatelliteUpdates() throws Exception {
        var state = new SatelliteStateService();
        var latch = new CountDownLatch(1);
        state.addListener(event -> latch.countDown());
        state.register("SAT-05", "host");
        assertTrue(latch.await(1, TimeUnit.SECONDS));

        var pool = Executors.newFixedThreadPool(8);
        for (int i = 0; i < 100; i++) {
            int n = i;
            pool.submit(() -> state.register("SAT-" + n, "host"));
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(2, TimeUnit.SECONDS));
        assertEquals(101, state.registeredCount());
    }

    @Test void stationDefaultUpdatesDoNotChangeAnActiveSatellitesConfirmedConfiguration() {
        var state = new SatelliteStateService();
        state.register("SAT-11", "127.0.0.1:6001");
        var confirmed = new SatelliteStateService.SatelliteConfiguration(1500, 3000, -10, 55, 70, 60, "SIMULATION");
        state.setSatelliteConfiguration("SAT-11", confirmed);

        var oldStation = state.getConfiguration();
        state.setStationConfiguration(new SatelliteStateService.StationConfiguration(
                oldStation.stationId(), oldStation.location(), oldStation.tcpPort(), oldStation.udpPort(),
                oldStation.offlineTimeoutMs(), 2500, 4000));

        assertEquals(confirmed, state.getSatelliteConfiguration("SAT-11"));
    }
}
