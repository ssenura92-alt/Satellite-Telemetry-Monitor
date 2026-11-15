package com.satellite.client;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.satellite.api.CommandService;
import com.satellite.server.AlertManager;
import com.satellite.server.SatelliteActivityMonitor;
import com.satellite.server.SatelliteHandler;
import com.satellite.server.SatelliteManager;
import com.satellite.server.SatelliteStateService;
import com.satellite.server.TelemetryLogger;
import com.satellite.server.TelemetryProcessor;
import com.satellite.server.UDPReceiver;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class SatelliteHeartbeatIntegrationTest {
    @Test
    @Timeout(value = 25)
    void heartbeatContinuesWhenClientMonitorIsHeldAndManualTelemetryRemainsStable() throws Exception {
        SatelliteStateService previousState = SatelliteManager.getDefaultStateService();
        String previousLogs = System.getProperty("satellite.logs.dir");
        Path logs = Files.createTempDirectory("satellite-heartbeat-test-");
        System.setProperty("satellite.logs.dir", logs.toString());
        SatelliteStateService state = new SatelliteStateService();
        SatelliteManager manager = new SatelliteManager(state);
        CommandService commands = new CommandService(manager, state);
        TelemetryProcessor.setStateService(state);
        AlertManager.setStateService(state);
        UDPReceiver receiver = new UDPReceiver(0);
        Thread udpThread = new Thread(receiver::run, "Satellite-Heartbeat-Test-UDP");
        ExecutorService handlers = Executors.newCachedThreadPool();
        Thread acceptThread = null;
        SatelliteClient client = null;

        try (ServerSocket tcpListener = new ServerSocket(0)) {
            udpThread.setDaemon(true);
            udpThread.start();
            assertTrue(receiver.awaitReady(3, TimeUnit.SECONDS));
            acceptThread = new Thread(() -> {
                while (!tcpListener.isClosed()) {
                    try {
                        Socket socket = tcpListener.accept();
                        handlers.execute(new SatelliteHandler(socket, manager, state, commands));
                    } catch (java.io.IOException error) {
                        if (!tcpListener.isClosed()) throw new RuntimeException(error);
                        return;
                    }
                }
            }, "Satellite-Heartbeat-Test-TCP");
            acceptThread.setDaemon(true);
            acceptThread.start();

            client = SatelliteClient.forLocalSimulation(new SatelliteConfig(
                    "SAT-01", "127.0.0.1", tcpListener.getLocalPort(), receiver.boundPort()));
            client.start();
            SatelliteClient activeClient = client;
            await(() -> manager.isRegistered("SAT-01"), Duration.ofSeconds(3));
            activeClient.startTransmissions();
            await(() -> state.getSatellite("SAT-01").lastHeartbeatAt() != null, Duration.ofSeconds(3));
            assertEquals("MANUAL", state.getSatellite("SAT-01").configuration().telemetryMode());
            assertNull(state.getSatellite("SAT-01").latestTelemetry());

            ObjectNode reading = new ObjectMapper().createObjectNode()
                    .put("temperature", 31.5)
                    .put("battery", 68)
                    .put("altitude", 415)
                    .put("velocity", 7.3)
                    .put("signalStrength", 54);
            activeClient.submitManualTelemetry(reading);
            await(() -> state.getSatellite("SAT-01").latestTelemetry() != null, Duration.ofSeconds(3));
            var manualReading = state.getSatellite("SAT-01").latestTelemetry();
            Instant beforeManualHeartbeat = state.getSatellite("SAT-01").lastHeartbeatAt();
            await(() -> state.getSatellite("SAT-01").lastHeartbeatAt().isAfter(beforeManualHeartbeat), Duration.ofSeconds(3));
            assertEquals(manualReading, state.getSatellite("SAT-01").latestTelemetry());
            assertEquals(1, state.getTelemetry("SAT-01", null, null, null, 10).size());

            var pause = commands.send("SAT-01", "PAUSE");
            awaitCommand(state, pause.commandId(), "ACKNOWLEDGED");
            assertTrue(state.getSatellite("SAT-01").telemetryPaused());
            Instant beforePausedHeartbeat = state.getSatellite("SAT-01").lastHeartbeatAt();
            await(() -> state.getSatellite("SAT-01").lastHeartbeatAt().isAfter(beforePausedHeartbeat), Duration.ofSeconds(3));
            assertEquals(manualReading, state.getSatellite("SAT-01").latestTelemetry());
            assertEquals(1, state.getTelemetry("SAT-01", null, null, null, 10).size());

            long heartbeatsBeforeDelay = heartbeatEventCount();
            synchronized (activeClient) {
                Thread.sleep(5_200);
                assertEquals("PAUSED", state.getSatellite("SAT-01").status());
            }
            await(() -> heartbeatEventCount() >= heartbeatsBeforeDelay + 2, Duration.ofSeconds(3));
            assertTrue(state.getSatellite("SAT-01").heartbeatFresh());
            assertEquals("PAUSED", state.getSatellite("SAT-01").status());
            assertEquals(manualReading, state.getSatellite("SAT-01").latestTelemetry());
            assertEquals(1, state.getTelemetry("SAT-01", null, null, null, 10).size());
        } finally {
            if (client != null) client.stop();
            manager.disconnectAll();
            receiver.stop();
            udpThread.join(1500);
            handlers.shutdownNow();
            handlers.awaitTermination(2, TimeUnit.SECONDS);
            if (acceptThread != null) acceptThread.join(1500);
            SatelliteActivityMonitor.stop();
            TelemetryProcessor.setStateService(previousState);
            AlertManager.setStateService(previousState);
            SatelliteManager.setDefaultStateService(previousState);
            if (previousLogs == null) System.clearProperty("satellite.logs.dir");
            else System.setProperty("satellite.logs.dir", previousLogs);
            try (var paths = Files.walk(logs)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (java.io.IOException ignored) { }
                });
            }
        }
    }

    private static long heartbeatEventCount() {
        return TelemetryLogger.readCsv("events.csv", 10_000).stream()
                .filter(row -> row.length >= 3 && "SAT-01".equals(row[1]) && "HEARTBEAT_RECEIVED".equals(row[2]))
                .count();
    }

    private static void awaitCommand(SatelliteStateService state, String commandId, String expected) throws Exception {
        await(() -> state.getCommands("SAT-01").stream().anyMatch(command ->
                command.commandId().equals(commandId) && expected.equals(command.status())), Duration.ofSeconds(5));
    }

    private static void await(java.util.function.BooleanSupplier condition, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), "Timed out waiting for heartbeat state");
    }
}
