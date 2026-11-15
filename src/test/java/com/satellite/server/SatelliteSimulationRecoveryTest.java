package com.satellite.server;

import com.satellite.api.CommandService;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SatelliteSimulationRecoveryTest {
    @TempDir Path temporaryDirectory;

    @Test
    @Timeout(value = 25)
    void restartsClientWhenReceivedTelemetryAndHeartbeatBothGoStaleEvenIfSchedulersRemainActive() throws Exception {
        String previousLogs = System.getProperty("satellite.logs.dir");
        SatelliteStateService previousState = SatelliteManager.getDefaultStateService();
        System.setProperty("satellite.logs.dir", temporaryDirectory.toString());
        SatelliteStateService state = new SatelliteStateService();
        SatelliteManager manager = new SatelliteManager(state);
        CommandService commands = new CommandService(manager, state);
        TelemetryProcessor.setStateService(state);
        AlertManager.setStateService(state);
        UDPReceiver receiver = new UDPReceiver(0);
        Thread udpThread = new Thread(receiver::run, "Stale-Liveness-Recovery-UDP");
        ExecutorService handlers = Executors.newCachedThreadPool();
        AtomicInteger acceptedConnections = new AtomicInteger();
        AtomicReference<Throwable> acceptFailure = new AtomicReference<>();
        Thread acceptThread = null;
        SatelliteSimulationSupervisor supervisor = null;

        try (ServerSocket tcpListener = new ServerSocket(0)) {
            tcpListener.setSoTimeout(250);
            udpThread.setDaemon(true);
            udpThread.start();
            assertTrue(receiver.awaitReady(3, TimeUnit.SECONDS));
            acceptThread = startAcceptor(tcpListener, handlers, manager, state, commands,
                    acceptedConnections, acceptFailure);
            supervisor = new SatelliteSimulationSupervisor("127.0.0.1", tcpListener.getLocalPort(),
                    receiver.boundPort(), manager);

            supervisor.startSatellite("SAT-01");
            await(() -> state.getSatellite("SAT-01") != null && state.getSatellite("SAT-01").heartbeatFresh(),
                    Duration.ofSeconds(4));
            var simulation = new SatelliteStateService.SatelliteConfiguration(1000, 2000, 20, 80, 80, 75, "SIMULATION");
            var modeCommand = commands.updateConfig("SAT-01", simulation);
            await(() -> state.getCommands("SAT-01").stream().anyMatch(record ->
                    record.commandId().equals(modeCommand.commandId()) && "ACKNOWLEDGED".equals(record.status())),
                    Duration.ofSeconds(4));
            await(() -> state.getSatellite("SAT-01").telemetryFresh()
                    && state.getSatellite("SAT-01").heartbeatFresh(), Duration.ofSeconds(4));
            var oldConnection = manager.getSatellite("SAT-01");

            TelemetryProcessor.setStateService(new SatelliteStateService());
            await(() -> acceptedConnections.get() >= 2, Duration.ofSeconds(10));
            assertNotSame(oldConnection, manager.getSatellite("SAT-01"));
            assertEquals(1, manager.getConnectedSatelliteCount());
            assertTrue(supervisor.isRunning("SAT-01"));

            TelemetryProcessor.setStateService(state);
            await(() -> state.getSatellite("SAT-01").heartbeatFresh()
                    && state.getSatellite("SAT-01").telemetryFresh(), Duration.ofSeconds(5));
            await(() -> !state.getSatellite("SAT-01").recovering(), Duration.ofSeconds(3));
            assertEquals("ONLINE", state.getSatellite("SAT-01").status());
            assertEquals(2, acceptedConnections.get(), "A stale client should be replaced once, without duplicate sessions");
            assertNull(acceptFailure.get());
        } finally {
            if (supervisor != null) supervisor.close();
            manager.disconnectAll();
            commands.close();
            receiver.stop();
            udpThread.join(1_500);
            handlers.shutdownNow();
            handlers.awaitTermination(2, TimeUnit.SECONDS);
            if (acceptThread != null) acceptThread.join(1_500);
            SatelliteActivityMonitor.stop();
            TelemetryProcessor.setStateService(previousState);
            AlertManager.setStateService(previousState);
            SatelliteManager.setDefaultStateService(previousState);
            SatelliteActivityMonitor.setStateService(previousState);
            restoreLogs(previousLogs);
        }
    }

    @Test
    @Timeout(value = 20)
    void automaticallyRestartsUnexpectedlyDisconnectedManagedClientOnce() throws Exception {
        String previousLogs = System.getProperty("satellite.logs.dir");
        SatelliteStateService previousState = SatelliteManager.getDefaultStateService();
        System.setProperty("satellite.logs.dir", temporaryDirectory.toString());
        SatelliteStateService state = new SatelliteStateService();
        SatelliteManager manager = new SatelliteManager(state);
        CommandService commands = new CommandService(manager, state);
        TelemetryProcessor.setStateService(state);
        AlertManager.setStateService(state);
        UDPReceiver receiver = new UDPReceiver(0);
        Thread udpThread = new Thread(receiver::run, "Recovery-Test-UDP");
        ExecutorService handlers = Executors.newCachedThreadPool();
        AtomicInteger acceptedConnections = new AtomicInteger();
        AtomicReference<Throwable> acceptFailure = new AtomicReference<>();
        Thread acceptThread = null;
        SatelliteSimulationSupervisor supervisor = null;

        try (ServerSocket tcpListener = new ServerSocket(0)) {
            tcpListener.setSoTimeout(250);
            udpThread.setDaemon(true);
            udpThread.start();
            assertTrue(receiver.awaitReady(3, TimeUnit.SECONDS));
            acceptThread = startAcceptor(tcpListener, handlers, manager, state, commands,
                    acceptedConnections, acceptFailure);
            supervisor = new SatelliteSimulationSupervisor("127.0.0.1", tcpListener.getLocalPort(),
                    receiver.boundPort(), manager);

            supervisor.startSatellite("SAT-01");
            await(() -> state.getSatellite("SAT-01") != null
                    && state.getSatellite("SAT-01").heartbeatFresh(), Duration.ofSeconds(4));
            var oldConnection = manager.getSatellite("SAT-01");
            assertNotNull(oldConnection);

            manager.disconnectAll();

            await(() -> manager.isRegistered("SAT-01")
                    && manager.getSatellite("SAT-01") != oldConnection, Duration.ofSeconds(8));
            Thread.sleep(1_200);

            assertTrue(supervisor.isRunning("SAT-01"));
            assertEquals(1, manager.getConnectedSatelliteCount());
            assertEquals(1, manager.getConnectedSatelliteIds().size());
            assertEquals(2, acceptedConnections.get());
            assertTrue(state.getSatellite("SAT-01").heartbeatFresh());
            assertEquals(1, supervisor.getSatelliteIds().stream().filter("SAT-01"::equals).count());
            assertNull(acceptFailure.get());
        } finally {
            if (supervisor != null) supervisor.close();
            manager.disconnectAll();
            commands.close();
            receiver.stop();
            udpThread.join(1_500);
            handlers.shutdownNow();
            handlers.awaitTermination(2, TimeUnit.SECONDS);
            if (acceptThread != null) acceptThread.join(1_500);
            SatelliteActivityMonitor.stop();
            TelemetryProcessor.setStateService(previousState);
            AlertManager.setStateService(previousState);
            SatelliteManager.setDefaultStateService(previousState);
            SatelliteActivityMonitor.setStateService(previousState);
            restoreLogs(previousLogs);
        }
    }

    @Test
    @Timeout(value = 20)
    void pausedSatelliteIsNotRestartedWhenHeartbeatReceptionIsTemporarilyLost() throws Exception {
        String previousLogs = System.getProperty("satellite.logs.dir");
        SatelliteStateService previousState = SatelliteManager.getDefaultStateService();
        System.setProperty("satellite.logs.dir", temporaryDirectory.toString());
        SatelliteStateService state = new SatelliteStateService();
        SatelliteManager manager = new SatelliteManager(state);
        CommandService commands = new CommandService(manager, state);
        TelemetryProcessor.setStateService(state);
        AlertManager.setStateService(state);
        UDPReceiver receiver = new UDPReceiver(0);
        Thread udpThread = new Thread(receiver::run, "Paused-Recovery-Test-UDP");
        ExecutorService handlers = Executors.newCachedThreadPool();
        AtomicInteger acceptedConnections = new AtomicInteger();
        AtomicReference<Throwable> acceptFailure = new AtomicReference<>();
        Thread acceptThread = null;
        SatelliteSimulationSupervisor supervisor = null;

        try (ServerSocket tcpListener = new ServerSocket(0)) {
            tcpListener.setSoTimeout(250);
            udpThread.setDaemon(true);
            udpThread.start();
            assertTrue(receiver.awaitReady(3, TimeUnit.SECONDS));
            acceptThread = startAcceptor(tcpListener, handlers, manager, state, commands,
                    acceptedConnections, acceptFailure);
            supervisor = new SatelliteSimulationSupervisor("127.0.0.1", tcpListener.getLocalPort(),
                    receiver.boundPort(), manager);

            supervisor.startSatellite("SAT-01");
            await(() -> state.getSatellite("SAT-01") != null
                    && state.getSatellite("SAT-01").heartbeatFresh(), Duration.ofSeconds(4));
            var pause = commands.send("SAT-01", "PAUSE");
            await(() -> state.getCommands("SAT-01").stream().anyMatch(record ->
                    record.commandId().equals(pause.commandId()) && "ACKNOWLEDGED".equals(record.status())),
                    Duration.ofSeconds(4));
            assertEquals("PAUSED", state.getSatellite("SAT-01").status());
            var registeredConnection = manager.getSatellite("SAT-01");

            TelemetryProcessor.setStateService(new SatelliteStateService());
            Thread.sleep(SatelliteStateService.DEFAULT_OFFLINE_TIMEOUT_MS + 1_500);

            var stale = state.getSatellite("SAT-01");
            assertTrue(stale.connected());
            assertTrue(stale.telemetryPaused());
            assertFalse(stale.heartbeatFresh());
            assertEquals("OFFLINE", stale.status());
            assertTrue(supervisor.isRunning("SAT-01"));
            assertSame(registeredConnection, manager.getSatellite("SAT-01"));
            assertEquals(1, acceptedConnections.get());
            assertEquals(1, manager.getConnectedSatelliteCount());

            TelemetryProcessor.setStateService(state);
            await(() -> state.getSatellite("SAT-01").heartbeatFresh(), Duration.ofSeconds(4));
            assertSame(registeredConnection, manager.getSatellite("SAT-01"));
            assertEquals("PAUSED", state.getSatellite("SAT-01").status());
            assertNull(acceptFailure.get());
        } finally {
            if (supervisor != null) supervisor.close();
            manager.disconnectAll();
            commands.close();
            receiver.stop();
            udpThread.join(1_500);
            handlers.shutdownNow();
            handlers.awaitTermination(2, TimeUnit.SECONDS);
            if (acceptThread != null) acceptThread.join(1_500);
            SatelliteActivityMonitor.stop();
            TelemetryProcessor.setStateService(previousState);
            AlertManager.setStateService(previousState);
            SatelliteManager.setDefaultStateService(previousState);
            SatelliteActivityMonitor.setStateService(previousState);
            restoreLogs(previousLogs);
        }
    }

    private static Thread startAcceptor(ServerSocket tcpListener, ExecutorService handlers,
            SatelliteManager manager, SatelliteStateService state, CommandService commands,
            AtomicInteger acceptedConnections, AtomicReference<Throwable> failure) {
        Thread thread = new Thread(() -> {
            while (!tcpListener.isClosed()) {
                try {
                    var socket = tcpListener.accept();
                    acceptedConnections.incrementAndGet();
                    handlers.execute(new SatelliteHandler(socket, manager, state, commands));
                } catch (SocketTimeoutException ignored) {
                } catch (SocketException error) {
                    if (!tcpListener.isClosed()) failure.compareAndSet(null, error);
                    return;
                } catch (java.io.IOException error) {
                    if (!tcpListener.isClosed()) failure.compareAndSet(null, error);
                    return;
                }
            }
        }, "Recovery-Test-TCP-Acceptor");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void restoreLogs(String previousLogs) {
        if (previousLogs == null) System.clearProperty("satellite.logs.dir");
        else System.setProperty("satellite.logs.dir", previousLogs);
    }

    private static void await(java.util.function.BooleanSupplier condition, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), "Timed out waiting for managed satellite recovery");
    }
}
