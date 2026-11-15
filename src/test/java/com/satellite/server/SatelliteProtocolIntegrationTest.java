package com.satellite.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.satellite.api.CommandService;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SatelliteProtocolIntegrationTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test void routesCommandsAndAppliesConfigOnlyAfterSuccessfulCorrelatedAck() throws Exception {
        var previousState = SatelliteManager.getDefaultStateService();
        var state = new SatelliteStateService();
        var manager = new SatelliteManager(state);
        var api = new CommandService(manager, state);
        try (var listener = new ServerSocket(0);
             var client = new Socket("127.0.0.1", listener.getLocalPort());
             var station = listener.accept()) {
            var handler = new SatelliteHandler(station, manager, state, api);
            Thread handlerThread = new Thread(handler);
            handlerThread.setDaemon(true);
            handlerThread.start();
            var writer = new PrintWriter(client.getOutputStream(), true, StandardCharsets.UTF_8);
            var reader = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
            writer.println("{\"type\":\"REGISTER\",\"satelliteId\":\"SAT-42\"}");
            await(() -> manager.isConnected("SAT-42")
                    && state.getSatellite("SAT-42") != null
                    && state.getSatellite("SAT-42").connected());

            var cmd = api.send("SAT-42", "STATUS");
            assertCommandHistory(state, "SAT-42", cmd.commandId(), "PENDING");
            JsonNode commandMessage = mapper.readTree(reader.readLine());
            assertEquals("COMMAND", commandMessage.path("type").asText());
            assertEquals(cmd.commandId(), commandMessage.path("commandId").asText());
            writer.println("{\"type\":\"ACK\",\"satelliteId\":\"SAT-42\",\"commandId\":\"" + cmd.commandId() + "\",\"status\":\"SUCCESS\"}");
            await(() -> api.getClass() != null && state.getCommands("SAT-42").stream().anyMatch(c -> c.commandId().equals(cmd.commandId()) && "ACKNOWLEDGED".equals(c.status())));
            assertCommandHistory(state, "SAT-42", cmd.commandId(), "ACKNOWLEDGED");

            var failedCommand = api.send("SAT-42", "STATUS");
            JsonNode failedMessage = mapper.readTree(reader.readLine());
            writer.println("{\"type\":\"ACK\",\"satelliteId\":\"SAT-42\",\"commandId\":\"" + failedMessage.path("commandId").asText() + "\",\"status\":\"FAILED\"}");
            await(() -> state.getCommands("SAT-42").stream().anyMatch(c -> c.commandId().equals(failedCommand.commandId()) && "FAILED".equals(c.status())));
            assertCommandHistory(state, "SAT-42", failedCommand.commandId(), "FAILED");
            assertEquals("Satellite rejected command: FAILED", state.getCommands("SAT-42").stream()
                    .filter(record -> record.commandId().equals(failedCommand.commandId())).findFirst().orElseThrow().error());

            var before = state.getSatelliteConfiguration("SAT-42");
            var requested = new SatelliteStateService.SatelliteConfiguration(1500, 3000, -10, 55, 70, 60);
            var pending = api.updateConfig("SAT-42", requested);
            JsonNode configMessage = mapper.readTree(reader.readLine());
            assertEquals("CONFIG_UPDATE", configMessage.path("type").asText());
            assertEquals(pending.commandId(), configMessage.path("commandId").asText());
            assertEquals(before, state.getSatelliteConfiguration("SAT-42"));
            writer.println("{\"type\":\"ACK\",\"satelliteId\":\"SAT-42\",\"commandId\":\"" + pending.commandId() + "\",\"status\":\"FAILED\"}");
            await(() -> state.getCommands("SAT-42").stream().anyMatch(c -> c.commandId().equals(pending.commandId()) && "FAILED".equals(c.status())));
            assertCommandHistory(state, "SAT-42", pending.commandId(), "FAILED");
            assertEquals(before, state.getSatelliteConfiguration("SAT-42"));

            var pendingSuccess = api.updateConfig("SAT-42", requested);
            JsonNode secondConfigMessage = mapper.readTree(reader.readLine());
            writer.println("{\"type\":\"ACK\",\"satelliteId\":\"SAT-42\",\"commandId\":\"" + secondConfigMessage.path("commandId").asText() + "\",\"status\":\"SUCCESS\"}");
            await(() -> requested.equals(state.getSatelliteConfiguration("SAT-42")));
            assertEquals(pendingSuccess.commandId(), secondConfigMessage.path("commandId").asText());
            assertCommandHistory(state, "SAT-42", pendingSuccess.commandId(), "ACKNOWLEDGED");

            var manual = api.submitManualTelemetry("SAT-42", 29, 72, 410, 7.1, 62);
            JsonNode manualMessage = mapper.readTree(reader.readLine());
            assertEquals("MANUAL_TELEMETRY", manualMessage.path("type").asText());
            assertEquals(manual.commandId(), manualMessage.path("commandId").asText());
            assertEquals(410, manualMessage.path("telemetry").path("altitude").asDouble());
            writer.println("{\"type\":\"ACK\",\"satelliteId\":\"SAT-42\",\"commandId\":\"" + manual.commandId() + "\",\"status\":\"SUCCESS\"}");
            await(() -> state.getCommands("SAT-42").stream().anyMatch(c -> c.commandId().equals(manual.commandId()) && "ACKNOWLEDGED".equals(c.status())));
            assertCommandHistory(state, "SAT-42", manual.commandId(), "ACKNOWLEDGED");

            var simulation = new SatelliteStateService.SatelliteConfiguration(1200, 2500, -10, 55, 70, 60, "SIMULATION");
            var modeChange = api.updateConfig("SAT-42", simulation);
            JsonNode modeMessage = mapper.readTree(reader.readLine());
            assertEquals("SIMULATION", modeMessage.path("config").path("telemetryMode").asText());
            assertEquals(requested, state.getSatelliteConfiguration("SAT-42"));
            writer.println("{\"type\":\"ACK\",\"satelliteId\":\"SAT-42\",\"commandId\":\"" + modeChange.commandId() + "\",\"status\":\"SUCCESS\"}");
            await(() -> simulation.equals(state.getSatelliteConfiguration("SAT-42")));
            assertThrows(com.satellite.api.ApiException.class, () -> api.submitManualTelemetry("SAT-42", 25, 80, 400, 7, 75));

            var pause = api.send("SAT-42", "PAUSE");
            JsonNode pauseMessage = mapper.readTree(reader.readLine());
            assertEquals(pause.commandId(), pauseMessage.path("commandId").asText());
            assertFalse(state.getSatellite("SAT-42").telemetryPaused());
            writer.println("{\"type\":\"ACK\",\"satelliteId\":\"SAT-42\",\"commandId\":\"wrong-id\",\"status\":\"SUCCESS\"}");
            Thread.sleep(30);
            assertFalse(state.getSatellite("SAT-42").telemetryPaused());
            writer.println("{\"type\":\"ACK\",\"satelliteId\":\"SAT-42\",\"commandId\":\"" + pause.commandId() + "\",\"status\":\"SUCCESS\"}");
            await(() -> state.getSatellite("SAT-42").telemetryPaused());
            assertCommandHistory(state, "SAT-42", pause.commandId(), "ACKNOWLEDGED");

            var resume = api.send("SAT-42", "RESUME");
            JsonNode resumeMessage = mapper.readTree(reader.readLine());
            assertEquals(resume.commandId(), resumeMessage.path("commandId").asText());
            writer.println("{\"type\":\"ACK\",\"satelliteId\":\"SAT-42\",\"commandId\":\"" + resume.commandId() + "\",\"status\":\"SUCCESS\"}");
            await(() -> !state.getSatellite("SAT-42").telemetryPaused()
                    && state.getCommands("SAT-42").stream().anyMatch(command ->
                            command.commandId().equals(resume.commandId()) && "ACKNOWLEDGED".equals(command.status())));
            assertCommandHistory(state, "SAT-42", resume.commandId(), "ACKNOWLEDGED");

            var status = api.send("SAT-42", "STATUS");
            JsonNode statusMessage = mapper.readTree(reader.readLine());
            assertEquals("SAT-42", statusMessage.path("satelliteId").asText());
            assertEquals(status.commandId(), statusMessage.path("commandId").asText());
            writer.println("{\"type\":\"ACK\",\"satelliteId\":\"SAT-42\",\"commandId\":\"" + status.commandId() + "\",\"status\":\"SUCCESS\"}");
            await(() -> state.getCommands("SAT-42").stream().anyMatch(record -> record.commandId().equals(status.commandId()) && "ACKNOWLEDGED".equals(record.status())));
            assertEquals(1L, state.getCommands("SAT-42").stream().filter(record -> record.commandId().equals(status.commandId())).count());

            var restart = api.send("SAT-42", "RESTART");
            JsonNode restartMessage = mapper.readTree(reader.readLine());
            assertEquals(restart.commandId(), restartMessage.path("commandId").asText());
            writer.println("{\"type\":\"ACK\",\"satelliteId\":\"SAT-42\",\"commandId\":\"" + restart.commandId() + "\",\"status\":\"SUCCESS\"}");
            await(() -> state.getCommands("SAT-42").stream().anyMatch(record -> record.commandId().equals(restart.commandId()) && "ACKNOWLEDGED".equals(record.status())));
            assertEquals("SIMULATION", state.getSatelliteConfiguration("SAT-42").telemetryMode());
            assertCommandHistory(state, "SAT-42", restart.commandId(), "ACKNOWLEDGED");

            var statusAfterRestart = api.send("SAT-42", "STATUS");
            JsonNode statusAfterRestartMessage = mapper.readTree(reader.readLine());
            assertEquals(statusAfterRestart.commandId(), statusAfterRestartMessage.path("commandId").asText());
            writer.println("{\"type\":\"ACK\",\"satelliteId\":\"SAT-42\",\"commandId\":\""
                    + statusAfterRestart.commandId() + "\",\"status\":\"SUCCESS\"}");
            assertCommandHistory(state, "SAT-42", statusAfterRestart.commandId(), "ACKNOWLEDGED");
            assertSame(station, manager.getSatellite("SAT-42"));
        } finally {
            SatelliteManager.setDefaultStateService(previousState);
            SatelliteActivityMonitor.setStateService(previousState);
        }
    }

    @Test void recordsTimedOutCommandOnce() throws Exception {
        var state = new SatelliteStateService();
        var previousState = SatelliteManager.getDefaultStateService();
        var manager = new SatelliteManager(state);
        var api = new CommandService(manager, state);
        try (var listener = new ServerSocket(0);
             var client = new Socket("127.0.0.1", listener.getLocalPort());
             var station = listener.accept()) {
            assertTrue(manager.registerSatellite("SAT-44", station));
            var reader = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
            var pending = api.send("SAT-44", "STATUS");
            assertEquals(pending.commandId(), mapper.readTree(reader.readLine()).path("commandId").asText());
            assertCommandHistory(state, "SAT-44", pending.commandId(), "PENDING");
            await(() -> state.getCommands("SAT-44").stream().anyMatch(c -> c.commandId().equals(pending.commandId()) && "TIMEOUT".equals(c.status())), 7);
            assertCommandHistory(state, "SAT-44", pending.commandId(), "TIMEOUT");
        } finally {
            SatelliteManager.setDefaultStateService(previousState);
            SatelliteActivityMonitor.setStateService(previousState);
        }
    }

    @Test void processesUdpPayloadAndCreatesReadingsAndAlertsWithoutChangingCsvShape() throws Exception {
        var temp = java.nio.file.Files.createTempDirectory("sat-logs-");
        String previous = System.getProperty("satellite.logs.dir");
        var previousState = SatelliteManager.getDefaultStateService();
        System.setProperty("satellite.logs.dir", temp.toString());
        var state = new SatelliteStateService();
        SatelliteManager.setDefaultStateService(state);
        TelemetryProcessor.setStateService(state);
        SatelliteActivityMonitor.setStateService(state);
        AlertManager.setStateService(state);
        state.register("SAT-43", "127.0.0.1:0");
        var receiver = new UDPReceiver(0);
        var receiverThread = new Thread(receiver::run);
        receiverThread.setDaemon(true);
        try {
            receiverThread.start();
            await(receiver::isBound);
            try (var sender = new DatagramSocket()) {
                send(sender, receiver.boundPort(), "{\"type\":\"TELEMETRY\",\"satelliteId\":\"SAT-45\",\"temperature\":25,\"battery\":80,\"altitude\":400,\"velocity\":7,\"signalStrength\":50}");
                send(sender, receiver.boundPort(), "{\"type\":\"TELEMETRY\",\"satelliteId\":\"SAT-43\",\"temperature\":75,\"battery\":10,\"altitude\":400,\"velocity\":7,\"signalStrength\":50}");
                send(sender, receiver.boundPort(), "{\"type\":\"TELEMETRY\",\"satelliteId\":\"SAT-43\",\"temperature\":75,\"battery\":10,\"altitude\":400,\"velocity\":7,\"signalStrength\":50}");
                send(sender, receiver.boundPort(), "{\"type\":\"HEARTBEAT\",\"satelliteId\":\"SAT-43\"}");
            }
            await(() -> state.getTelemetry("SAT-43", null, null, null, 10).size() == 2);
            assertNull(state.getSatellite("SAT-45"));
            await(() -> state.getSatellite("SAT-43") != null && state.getSatellite("SAT-43").lastHeartbeatAt() != null);
            assertEquals(2, state.getTelemetry("SAT-43", null, null, null, 10).size());
            assertEquals(2, state.getAlerts("SAT-43", null, null, null).size());
            assertEquals(2, state.getTelemetryHistory("SAT-43", null, null, 10).size());
            assertEquals(1, TelemetryLogger.readCsv("events.csv", 20).stream().filter(row -> row[2].equals("HIGH_TEMPERATURE")).count());
            assertEquals(1, TelemetryLogger.readCsv("events.csv", 20).stream().filter(row -> row[2].equals("LOW_BATTERY")).count());
            assertEquals(7, TelemetryLogger.readCsv("telemetry.csv", 10).getFirst().length);
            assertEquals(3, TelemetryLogger.readCsv("events.csv", 10).getFirst().length);
            assertNotNull(state.getSatellite("SAT-43").lastHeartbeatAt());
            var readingBeforeHeartbeat = state.getSatellite("SAT-43").latestTelemetry();
            assertEquals(75, readingBeforeHeartbeat.temperature());
            assertEquals(10, readingBeforeHeartbeat.battery());
            sendToRegisteredSatellite(receiver.boundPort(), "{\"type\":\"TELEMETRY\",\"satelliteId\":\"SAT-43\",\"temperature\":25,\"battery\":80,\"altitude\":400,\"velocity\":7,\"signalStrength\":50}");
            await(() -> state.getTelemetry("SAT-43", null, null, null, 10).size() == 3);
            await(() -> state.getAlerts("SAT-43", null, null, null).stream()
                    .filter(alert -> !"COMMUNICATION_LOST".equals(alert.type()))
                    .allMatch(alert -> "RESOLVED".equals(alert.status())));
            assertEquals(1, TelemetryLogger.readCsv("events.csv", 20).stream().filter(row -> row[2].equals("HIGH_TEMPERATURE")).count());
            assertEquals(1, TelemetryLogger.readCsv("events.csv", 20).stream().filter(row -> row[2].equals("LOW_BATTERY")).count());
            SatelliteActivityMonitor.setTimeout(5);
            Thread.sleep(10);
            SatelliteActivityMonitor.checkOfflineNow();
            assertFalse(state.getSatellite("SAT-43").online());
            assertTrue(state.getAlerts("SAT-43", "CRITICAL", null, null).stream()
                    .anyMatch(alert -> alert.type().equals("COMMUNICATION_LOST")));
            assertTrue(TelemetryLogger.readCsv("events.csv", 10).stream().anyMatch(row -> row[2].equals("SATELLITE_OFFLINE")));
        } finally {
            SatelliteActivityMonitor.setTimeout(SatelliteStateService.DEFAULT_OFFLINE_TIMEOUT_MS);
            receiver.stop();
            SatelliteActivityMonitor.stop();
            TelemetryProcessor.setStateService(previousState);
            SatelliteActivityMonitor.setStateService(previousState);
            AlertManager.setStateService(previousState);
            if (previous == null) System.clearProperty("satellite.logs.dir"); else System.setProperty("satellite.logs.dir", previous);
            try (var paths = java.nio.file.Files.walk(temp)) { paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { java.nio.file.Files.deleteIfExists(p); } catch (Exception ignored) { } }); }
        }
    }

    private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        await(condition, 2);
    }

    private static void await(java.util.function.BooleanSupplier condition, long timeoutSeconds) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() < end) { if (condition.getAsBoolean()) return; Thread.sleep(10); }
        assertTrue(condition.getAsBoolean(), "Timed out waiting for protocol state");
    }

    private static void assertCommandHistory(SatelliteStateService state, String satelliteId, String commandId, String status) throws InterruptedException {
        await(() -> state.getCommands(satelliteId).stream().anyMatch(c ->
                c.commandId().equals(commandId) && status.equals(c.status())), 2);
        var records = state.getCommands(satelliteId).stream().filter(c -> c.commandId().equals(commandId)).toList();
        assertEquals(1, records.size());
        assertEquals(status, records.getFirst().status());
    }

    private static void send(DatagramSocket socket, int port, String message) throws Exception {
        byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
        socket.send(new DatagramPacket(bytes, bytes.length, InetAddress.getLoopbackAddress(), port));
    }

    private static void sendToRegisteredSatellite(int port, String message) throws Exception {
        try (var socket = new DatagramSocket()) { send(socket, port, message); }
    }
}
