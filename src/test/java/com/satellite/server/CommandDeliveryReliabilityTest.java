package com.satellite.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.satellite.api.ApiException;
import com.satellite.api.CommandService;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

class CommandDeliveryReliabilityTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @Timeout(10)
    void closedSocketFailsCommandWithReasonAndRemovesThatSession() throws Exception {
        SatelliteStateService previousState = SatelliteManager.getDefaultStateService();
        SatelliteStateService state = new SatelliteStateService();
        SatelliteManager manager = new SatelliteManager(state);
        CommandService commands = new CommandService(manager, state);
        try (ServerSocket listener = new ServerSocket(0);
             Socket peer = new Socket("127.0.0.1", listener.getLocalPort());
             Socket station = listener.accept()) {
            assertTrue(manager.registerSatellite("SAT-51", station));
            station.close();

            var failed = commands.send("SAT-51", "STATUS");

            assertEquals("FAILED", failed.status());
            assertTrue(failed.error().contains("TCP session for SAT-51 is closed or shut down"));
            assertFalse(manager.isConnected("SAT-51"));
            assertFalse(state.getSatellite("SAT-51").connected());
            assertEquals(1, state.getCommands("SAT-51").stream()
                    .filter(record -> record.commandId().equals(failed.commandId())).count());
        } finally {
            commands.close();
            manager.disconnectAll();
            SatelliteManager.setDefaultStateService(previousState);
            SatelliteActivityMonitor.setStateService(previousState);
        }
    }

    @Test
    @Timeout(10)
    void actualTcpResetReportsSocketFailureAndAllowsNewRegistration() throws Exception {
        SatelliteStateService previousState = SatelliteManager.getDefaultStateService();
        SatelliteStateService state = new SatelliteStateService();
        SatelliteManager manager = new SatelliteManager(state);
        CommandHandler handler = new CommandHandler(manager, state);
        try (ServerSocket listener = new ServerSocket(0);
             Socket oldPeer = new Socket("127.0.0.1", listener.getLocalPort());
             Socket oldStation = listener.accept()) {
            assertTrue(manager.registerSatellite("SAT-52", oldStation));
            oldPeer.setSoLinger(true, 0);
            oldPeer.close();

            SocketException reset = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (reset == null && System.nanoTime() < deadline) {
                try {
                    oldStation.getInputStream().read();
                } catch (SocketException error) {
                    reset = error;
                }
                if (reset == null) Thread.sleep(10);
            }
            assertNotNull(reset, "Expected the accepted TCP socket to observe the peer reset");

            var result = handler.deliverCommand("SAT-52", "reset-command", "STATUS", oldStation);

            assertFalse(result.delivered());
            assertTrue(result.connectionLost());
            assertTrue(result.error().startsWith("TCP write failed for SAT-52:"), result.error());
            assertTrue(result.error().contains("SocketException"), result.error());
            assertNull(manager.getSatellite("SAT-52"));
            assertFalse(state.getSatellite("SAT-52").connected());

            try (Socket newPeer = new Socket("127.0.0.1", listener.getLocalPort());
                 Socket newStation = listener.accept()) {
                assertTrue(manager.registerSatellite("SAT-52", newStation));
                assertSame(newStation, manager.getSatellite("SAT-52"));
                assertTrue(state.getSatellite("SAT-52").connected());
            }
        } finally {
            manager.disconnectAll();
            SatelliteManager.setDefaultStateService(previousState);
            SatelliteActivityMonitor.setStateService(previousState);
        }
    }

    @Test
    @Timeout(10)
    void configurationDeliveryFailureStoresUnderlyingSocketReason() throws Exception {
        SatelliteStateService previousState = SatelliteManager.getDefaultStateService();
        SatelliteStateService state = new SatelliteStateService();
        SatelliteManager manager = new SatelliteManager(state);
        CommandService commands = new CommandService(manager, state);
        try (ServerSocket listener = new ServerSocket(0);
             Socket peer = new Socket("127.0.0.1", listener.getLocalPort());
             Socket station = listener.accept()) {
            assertTrue(manager.registerSatellite("SAT-53", station));
            station.close();
            var requested = new SatelliteStateService.SatelliteConfiguration(1500, 2500, 10, 60, 70, 65);

            ApiException error = assertThrows(ApiException.class, () -> commands.updateConfig("SAT-53", requested));

            assertTrue(error.getMessage().contains("TCP session for SAT-53 is closed or shut down"));
            var failed = state.getCommands("SAT-53").getFirst();
            assertEquals("CONFIG_UPDATE", failed.command());
            assertEquals("FAILED", failed.status());
            assertEquals(error.getMessage(), failed.error());
            assertFalse(state.getSatellite("SAT-53").connected());
        } finally {
            commands.close();
            manager.disconnectAll();
            SatelliteManager.setDefaultStateService(previousState);
            SatelliteActivityMonitor.setStateService(previousState);
        }
    }

    @Test
    @Timeout(12)
    void oldHandlerCleanupDoesNotFailCommandsOnReplacementConnection() throws Exception {
        SatelliteStateService previousState = SatelliteManager.getDefaultStateService();
        SatelliteStateService state = new SatelliteStateService();
        SatelliteManager manager = new SatelliteManager(state);
        CommandService commands = new CommandService(manager, state);
        Thread oldHandlerThread = null;
        Thread newHandlerThread = null;
        try (ServerSocket listener = new ServerSocket(0);
             Socket oldPeer = new Socket("127.0.0.1", listener.getLocalPort());
             Socket oldStation = listener.accept()) {
            Thread oldThread = startHandler(oldStation, manager, state, commands, "Old-SAT-Handler");
            oldHandlerThread = oldThread;
            PrintWriter oldWriter = new PrintWriter(oldPeer.getOutputStream(), true, StandardCharsets.UTF_8);
            oldWriter.println("{\"type\":\"REGISTER\",\"satelliteId\":\"SAT-54\"}");
            await(() -> manager.getSatellite("SAT-54") == oldStation, Duration.ofSeconds(2));
            assertTrue(manager.removeSatellite("SAT-54", oldStation));

            try (Socket newPeer = new Socket("127.0.0.1", listener.getLocalPort());
                 Socket newStation = listener.accept()) {
                Thread newThread = startHandler(newStation, manager, state, commands, "New-SAT-Handler");
                newHandlerThread = newThread;
                PrintWriter newWriter = new PrintWriter(newPeer.getOutputStream(), true, StandardCharsets.UTF_8);
                BufferedReader newReader = new BufferedReader(new InputStreamReader(
                        newPeer.getInputStream(), StandardCharsets.UTF_8));
                newWriter.println("{\"type\":\"REGISTER\",\"satelliteId\":\"SAT-54\"}");
                await(() -> manager.getSatellite("SAT-54") == newStation, Duration.ofSeconds(2));

                oldPeer.close();
                await(() -> !oldThread.isAlive(), Duration.ofSeconds(2));
                assertSame(newStation, manager.getSatellite("SAT-54"));

                var pending = commands.send("SAT-54", "STATUS");
                JsonNode message = mapper.readTree(newReader.readLine());
                assertEquals(pending.commandId(), message.path("commandId").asText());
                assertEquals("PENDING", state.getCommands("SAT-54").stream()
                        .filter(record -> record.commandId().equals(pending.commandId())).findFirst().orElseThrow().status());
                newWriter.println(acknowledgement(pending.commandId(), "SAT-54"));
                await(() -> state.getCommands("SAT-54").stream().anyMatch(record ->
                        record.commandId().equals(pending.commandId()) && "ACKNOWLEDGED".equals(record.status())),
                        Duration.ofSeconds(2));
            }
        } finally {
            if (oldHandlerThread != null) oldHandlerThread.join(1000);
            if (newHandlerThread != null) newHandlerThread.join(1000);
            commands.close();
            manager.disconnectAll();
            SatelliteManager.setDefaultStateService(previousState);
            SatelliteActivityMonitor.setStateService(previousState);
        }
    }

    @Test
    @Timeout(10)
    void concurrentCommandWritesKeepEachJsonFrameIntact() throws Exception {
        SatelliteStateService state = new SatelliteStateService();
        SatelliteManager manager = new SatelliteManager(state);
        CommandHandler handler = new CommandHandler(manager, state);
        ExecutorService senders = Executors.newFixedThreadPool(8);
        try (ServerSocket listener = new ServerSocket(0);
             Socket peer = new Socket("127.0.0.1", listener.getLocalPort());
             Socket station = listener.accept()) {
            assertTrue(manager.registerSatellite("SAT-55", station));
            BufferedReader reader = new BufferedReader(new InputStreamReader(peer.getInputStream(), StandardCharsets.UTF_8));
            Set<String> commandIds = new HashSet<>();
            Set<String> receivedIds = new HashSet<>();
            for (int i = 0; i < 64; i++) commandIds.add("parallel-" + i);
            var results = commandIds.stream().map(id -> senders.submit(() ->
                    handler.deliverCommand("SAT-55", id, "STATUS", station))).toList();

            for (int i = 0; i < commandIds.size(); i++) {
                JsonNode message = mapper.readTree(reader.readLine());
                assertNotNull(message);
                assertEquals("COMMAND", message.path("type").asText());
                assertEquals("STATUS", message.path("command").asText());
                receivedIds.add(message.path("commandId").asText());
            }
            for (Future<CommandHandler.DeliveryResult> result : results) assertTrue(result.get(2, TimeUnit.SECONDS).delivered());
            assertEquals(commandIds, receivedIds);
        } finally {
            senders.shutdownNow();
            senders.awaitTermination(2, TimeUnit.SECONDS);
            manager.disconnectAll();
        }
    }

    private Thread startHandler(Socket socket, SatelliteManager manager, SatelliteStateService state,
            CommandService commands, String name) {
        Thread thread = new Thread(new SatelliteHandler(socket, manager, state, commands), name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private String acknowledgement(String commandId, String satelliteId) throws Exception {
        return mapper.createObjectNode().put("type", "ACK").put("satelliteId", satelliteId)
                .put("commandId", commandId).put("status", "SUCCESS").toString();
    }

    private static void await(java.util.function.BooleanSupplier condition, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), "Timed out waiting for TCP session state");
    }
}
