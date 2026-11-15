package com.satellite.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.satellite.api.CommandService;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SatelliteSimulationSupervisorTest {
    @TempDir Path temporaryDirectory;
    private String previousLogsDirectory;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach void useIsolatedLogs() {
        previousLogsDirectory = System.getProperty("satellite.logs.dir");
        System.setProperty("satellite.logs.dir", temporaryDirectory.toString());
    }

    @AfterEach void restoreLogs() {
        if (previousLogsDirectory == null) System.clearProperty("satellite.logs.dir");
        else System.setProperty("satellite.logs.dir", previousLogsDirectory);
    }

    @Test
    @Timeout(value = 30)
    void startsOnlyExplicitlyRequestedClientsProcessesCommandsAndStopsGracefully() throws Exception {
        SatelliteStateService previousState = SatelliteManager.getDefaultStateService();
        SatelliteStateService state = new SatelliteStateService();
        SatelliteManager manager = new SatelliteManager(state);
        CommandService commands = new CommandService(manager, state);
        AtomicInteger acceptedConnections = new AtomicInteger();
        AtomicReference<Throwable> acceptFailure = new AtomicReference<>();
        ExecutorService handlerPool = Executors.newCachedThreadPool();
        SatelliteSimulationSupervisor supervisor = null;
        Thread acceptThread = null;

        try (ServerSocket tcpListener = new ServerSocket(0);
             DatagramSocket udpListener = new DatagramSocket(0)) {
            tcpListener.setSoTimeout(1000);
            udpListener.setSoTimeout(200);
            supervisor = new SatelliteSimulationSupervisor("127.0.0.1", tcpListener.getLocalPort(),
                    udpListener.getLocalPort(), manager);
            SatelliteSimulationSupervisor activeSupervisor = supervisor;
            assertTrue(supervisor.getSatelliteIds().isEmpty());
            assertEquals(0, state.registeredCount());
            assertNull(state.getSatellite("SAT-01"));
            assertNull(state.getSatellite("SAT-02"));
            assertNull(state.getSatellite("SAT-03"));
            acceptThread = new Thread(() -> {
                while (!tcpListener.isClosed()) {
                    try {
                        var socket = tcpListener.accept();
                        acceptedConnections.incrementAndGet();
                        handlerPool.execute(new SatelliteHandler(socket, manager, state, commands));
                    } catch (SocketException error) {
                        if (!tcpListener.isClosed()) acceptFailure.compareAndSet(null, error);
                        return;
                    } catch (SocketTimeoutException error) {
                        continue;
                    } catch (java.io.IOException error) {
                        acceptFailure.compareAndSet(null, error);
                        return;
                    }
                }
            }, "Supervisor-Test-Acceptor");
            acceptThread.setDaemon(true);
            acceptThread.start();

            assertTrue(manager.getConnectedSatelliteIds().isEmpty());
            assertEquals(0, state.registeredCount());
            assertTrue(supervisor.getSatelliteIds().isEmpty());

            supervisor.startSatellite("SAT-01");
            await(() -> manager.isConnected("SAT-01"), Duration.ofSeconds(5));
            assertEquals(Set.of("SAT-01"), manager.getConnectedSatelliteIds());
            assertEquals(List.of("SAT-01"), supervisor.getSatelliteIds());
            assertEquals(Set.of("SAT-01"), state.getSatellites().stream()
                    .map(SatelliteStateService.SatelliteView::id).collect(java.util.stream.Collectors.toSet()));
            assertFalse(manager.isRegistered("SAT-02"));
            assertFalse(manager.isRegistered("SAT-03"));
            supervisor.startSatellite("SAT-01");
            assertEquals(1, acceptedConnections.get(), "Repeated connect must not create another SAT-01 client");
            assertEquals(List.of("SAT-01"), supervisor.getSatelliteIds());

            supervisor.startSatellite("SAT-02");
            await(() -> manager.getConnectedSatelliteCount() == 2, Duration.ofSeconds(5));
            assertEquals(Set.of("SAT-01", "SAT-02"), manager.getConnectedSatelliteIds());
            assertEquals(List.of("SAT-01", "SAT-02"), supervisor.getSatelliteIds());
            assertFalse(manager.isRegistered("SAT-03"));
            assertEquals(2, acceptedConnections.get());

            supervisor.startSatellite("SAT-03");
            await(() -> manager.getConnectedSatelliteCount() == 3, Duration.ofSeconds(5));
            for (String satelliteId : SatelliteSimulationSupervisor.SATELLITE_IDS) supervisor.startSatellite(satelliteId);
            assertEquals(Set.copyOf(SatelliteSimulationSupervisor.SATELLITE_IDS), manager.getConnectedSatelliteIds());
            assertEquals(SatelliteSimulationSupervisor.SATELLITE_IDS, supervisor.getSatelliteIds());
            assertEquals(3, acceptedConnections.get());
            Set<String> telemetryIds = new HashSet<>();
            Set<String> heartbeatIds = new HashSet<>();
            long initialPacketsDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            while (heartbeatIds.size() < 3 && System.nanoTime() < initialPacketsDeadline) {
                DatagramPacket packet = receive(udpListener, state);
                if (packet == null) continue;
                JsonNode message = mapper.readTree(new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8));
                String satelliteId = message.path("satelliteId").asText();
                if ("TELEMETRY".equals(message.path("type").asText())) telemetryIds.add(satelliteId);
                if ("HEARTBEAT".equals(message.path("type").asText())) heartbeatIds.add(satelliteId);
            }
            assertTrue(telemetryIds.isEmpty());
            assertEquals(Set.copyOf(SatelliteSimulationSupervisor.SATELLITE_IDS), heartbeatIds);

            Map<String, double[]> manualValues = Map.of(
                    "SAT-01", new double[] {28, 70, 410, 7.1, 61},
                    "SAT-02", new double[] {36, 65, 430, 6.8, 52},
                    "SAT-03", new double[] {19, 88, 390, 7.4, 93});
            for (String satelliteId : SatelliteSimulationSupervisor.SATELLITE_IDS) {
                double[] values = manualValues.get(satelliteId);
                var manualCommand = commands.submitManualTelemetry(satelliteId, values[0], values[1],
                        values[2], values[3], values[4]);
                await(() -> state.getCommands(satelliteId).stream().anyMatch(record ->
                        record.commandId().equals(manualCommand.commandId()) && "ACKNOWLEDGED".equals(record.status())),
                        Duration.ofSeconds(5));
                assertEquals(1L, state.getCommands(satelliteId).stream()
                        .filter(record -> record.commandId().equals(manualCommand.commandId())).count());
            }
            Map<String, JsonNode> manualTelemetry = new HashMap<>();
            long manualTelemetryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (manualTelemetry.size() < 3 && System.nanoTime() < manualTelemetryDeadline) {
                DatagramPacket packet = receive(udpListener, state);
                if (packet == null) continue;
                JsonNode message = mapper.readTree(new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8));
                if ("TELEMETRY".equals(message.path("type").asText()))
                    manualTelemetry.put(message.path("satelliteId").asText(), message);
            }
            assertEquals(Set.copyOf(SatelliteSimulationSupervisor.SATELLITE_IDS), manualTelemetry.keySet());
            for (String satelliteId : SatelliteSimulationSupervisor.SATELLITE_IDS) {
                double[] values = manualValues.get(satelliteId);
                JsonNode packet = manualTelemetry.get(satelliteId);
                assertEquals(values[0], packet.path("temperature").asDouble(), 0.001);
                assertEquals(values[1], packet.path("battery").asDouble(), 0.001);
                assertEquals(values[2], packet.path("altitude").asDouble(), 0.001);
                assertEquals(values[3], packet.path("velocity").asDouble(), 0.001);
                assertEquals(values[4], packet.path("signalStrength").asDouble(), 0.001);
            }
            long manualStabilityDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
            while (System.nanoTime() < manualStabilityDeadline) {
                DatagramPacket packet = receive(udpListener, state);
                if (packet == null) continue;
                JsonNode message = mapper.readTree(new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8));
                assertFalse("TELEMETRY".equals(message.path("type").asText()), "Manual telemetry repeated without another update");
            }

            var statusCommand = commands.send("SAT-03", "STATUS");
            awaitCommand(state, statusCommand.commandId(), "ACKNOWLEDGED");
            assertEquals("SAT-03", state.getCommands("SAT-03").stream()
                    .filter(record -> record.commandId().equals(statusCommand.commandId())).findFirst().orElseThrow().satelliteId());
            var restartCommand = commands.send("SAT-03", "RESTART");
            awaitCommand(state, restartCommand.commandId(), "ACKNOWLEDGED");
            assertFalse(state.getSatellite("SAT-03").telemetryPaused());
            assertEquals("MANUAL", state.getSatelliteConfiguration("SAT-03").telemetryMode());

            var pauseCommand = commands.send("SAT-01", "PAUSE");
            awaitCommand(state, pauseCommand.commandId(), "ACKNOWLEDGED");
            assertTrue(state.getSatellite("SAT-01").telemetryPaused());
            var pausedError = assertThrows(com.satellite.api.ApiException.class,
                    () -> commands.submitManualTelemetry("SAT-01", 28, 70, 410, 7.1, 61));
            assertEquals("TELEMETRY_PAUSED", pausedError.code());

            for (String satelliteId : SatelliteSimulationSupervisor.SATELLITE_IDS) {
                var simulation = new SatelliteStateService.SatelliteConfiguration(1000, 2000, 20, 80, 80, 75, "SIMULATION");
                var modeCommand = commands.updateConfig(satelliteId, simulation);
                await(() -> state.getCommands(satelliteId).stream().anyMatch(record -> record.commandId().equals(modeCommand.commandId()) && "ACKNOWLEDGED".equals(record.status())), Duration.ofSeconds(5));
            }
            telemetryIds.clear();
            heartbeatIds.clear();
            long pausedTelemetryDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5500);
            while (System.nanoTime() < pausedTelemetryDeadline) {
                DatagramPacket packet = receive(udpListener, state);
                if (packet == null) continue;
                JsonNode message = mapper.readTree(new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8));
                String satelliteId = message.path("satelliteId").asText();
                if ("TELEMETRY".equals(message.path("type").asText())) telemetryIds.add(satelliteId);
                if ("HEARTBEAT".equals(message.path("type").asText())) heartbeatIds.add(satelliteId);
            }
            assertEquals(Set.of("SAT-02", "SAT-03"), telemetryIds);
            assertEquals(Set.copyOf(SatelliteSimulationSupervisor.SATELLITE_IDS), heartbeatIds);
            assertTrue(state.getSatellite("SAT-01").connected());
            assertTrue(state.getSatellite("SAT-01").telemetryPaused());
            assertTrue(manager.isConnected("SAT-01"));

            var resumeCommand = commands.send("SAT-01", "RESUME");
            awaitCommand(state, resumeCommand.commandId(), "ACKNOWLEDGED");
            assertFalse(state.getSatellite("SAT-01").telemetryPaused());
            long resumedTelemetryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            boolean sat01Resumed = false;
            while (!sat01Resumed && System.nanoTime() < resumedTelemetryDeadline) {
                DatagramPacket packet = receive(udpListener, state);
                if (packet == null) continue;
                JsonNode message = mapper.readTree(new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8));
                sat01Resumed = "TELEMETRY".equals(message.path("type").asText())
                        && "SAT-01".equals(message.path("satelliteId").asText());
            }
            assertTrue(sat01Resumed, "Resume should restore simulation telemetry for only the selected satellite");

            var requested = new SatelliteStateService.SatelliteConfiguration(1500, 3000, -10, 55, 61, 37, "SIMULATION");
            var command = commands.updateConfig("SAT-01", requested);
            assertEquals("PENDING", command.status());
            await(() -> state.getCommands("SAT-01").stream()
                    .anyMatch(record -> record.commandId().equals(command.commandId()) && "ACKNOWLEDGED".equals(record.status())),
                    Duration.ofSeconds(5));
            assertEquals(requested, state.getSatelliteConfiguration("SAT-01"));
            assertEquals(new SatelliteStateService.SatelliteConfiguration(1000, 2000, 20, 80, 80, 75, "SIMULATION"), state.getSatelliteConfiguration("SAT-02"));
            assertEquals(new SatelliteStateService.SatelliteConfiguration(1000, 2000, 20, 80, 80, 75, "SIMULATION"), state.getSatelliteConfiguration("SAT-03"));
            assertEquals(1L, state.getCommands("SAT-01").stream().filter(record -> record.commandId().equals(command.commandId())).count());

            Map<String, JsonNode> latestTelemetry = new HashMap<>();
            long configuredPacketsDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            while (System.nanoTime() < configuredPacketsDeadline) {
                DatagramPacket packet = receive(udpListener, state);
                if (packet == null) continue;
                JsonNode message = mapper.readTree(new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8));
                if ("TELEMETRY".equals(message.path("type").asText())) {
                    String satelliteId = message.path("satelliteId").asText();
                    latestTelemetry.put(satelliteId, message);
                }
                JsonNode sat01 = latestTelemetry.get("SAT-01");
                JsonNode sat02 = latestTelemetry.get("SAT-02");
                JsonNode sat03 = latestTelemetry.get("SAT-03");
                if (sat01 != null && sat02 != null && sat03 != null
                        && sat01.path("battery").asDouble() == 61
                        && sat02.path("battery").asDouble() == 80
                        && sat03.path("battery").asDouble() == 80) break;
            }
            assertEquals(61, latestTelemetry.get("SAT-01").path("battery").asDouble(), 0.001);
            assertEquals(37, latestTelemetry.get("SAT-01").path("signalStrength").asDouble(), 0.001);
            assertEquals(80, latestTelemetry.get("SAT-02").path("battery").asDouble(), 0.001);
            assertEquals(80, latestTelemetry.get("SAT-03").path("battery").asDouble(), 0.001);

            supervisor.stopSatellite("SAT-02");
            await(() -> manager.getSatellite("SAT-02") == null, Duration.ofSeconds(3));
            assertTrue(supervisor.isRunning("SAT-01"));
            assertFalse(supervisor.isRunning("SAT-02"));
            assertTrue(supervisor.isRunning("SAT-03"));
            supervisor.startSatellite("SAT-02");
            await(() -> manager.isConnected("SAT-02"), Duration.ofSeconds(5));
            assertEquals(3, manager.getConnectedSatelliteCount());
            assertEquals(4, acceptedConnections.get());
            assertNull(acceptFailure.get());

            activeSupervisor.close();
            await(() -> manager.getConnectedSatelliteCount() == 0, Duration.ofSeconds(3));
            for (String satelliteId : SatelliteSimulationSupervisor.SATELLITE_IDS) assertFalse(activeSupervisor.isRunning(satelliteId));
        } finally {
            if (supervisor != null) supervisor.close();
            manager.disconnectAll();
            handlerPool.shutdownNow();
            handlerPool.awaitTermination(2, TimeUnit.SECONDS);
            if (acceptThread != null) acceptThread.join(1500);
            SatelliteActivityMonitor.stop();
            SatelliteManager.setDefaultStateService(previousState);
            SatelliteActivityMonitor.setStateService(previousState);
        }
    }

    private DatagramPacket receive(DatagramSocket socket, SatelliteStateService state) throws Exception {
        byte[] buffer = new byte[2048];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        try {
            socket.receive(packet);
            JsonNode message = mapper.readTree(new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8));
            String satelliteId = message.path("satelliteId").asText();
            if ("HEARTBEAT".equals(message.path("type").asText())) {
                state.heartbeat(satelliteId);
            } else if ("TELEMETRY".equals(message.path("type").asText())) {
                state.telemetry(new SatelliteStateService.TelemetrySample(java.time.Instant.now(), satelliteId,
                        message.path("temperature").asDouble(), message.path("battery").asDouble(),
                        message.path("altitude").asDouble(), message.path("velocity").asDouble(),
                        message.path("signalStrength").asDouble()));
            }
            return packet;
        } catch (SocketTimeoutException ignored) {
            return null;
        }
    }

    private static void awaitCommand(SatelliteStateService state, String commandId, String status) throws Exception {
        await(() -> state.getCommands(null).stream()
                .anyMatch(record -> record.commandId().equals(commandId) && status.equals(record.status())),
                Duration.ofSeconds(5));
    }

    private static void await(java.util.function.BooleanSupplier condition, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), "Timed out waiting for satellite simulation state");
    }
}
