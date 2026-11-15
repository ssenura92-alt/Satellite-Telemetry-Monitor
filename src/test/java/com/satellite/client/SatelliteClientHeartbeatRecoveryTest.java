package com.satellite.client;

import com.satellite.api.CommandService;
import com.satellite.server.AlertManager;
import com.satellite.server.SatelliteActivityMonitor;
import com.satellite.server.SatelliteHandler;
import com.satellite.server.SatelliteManager;
import com.satellite.server.SatelliteStateService;
import com.satellite.server.TelemetryProcessor;
import com.satellite.server.UDPReceiver;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SatelliteClientHeartbeatRecoveryTest {
    @TempDir Path temporaryDirectory;

    @Test
    @Timeout(value = 25)
    void heartbeatFailuresRecoverIndependentlyWhileTelemetryAndTcpContinue() throws Exception {
        String previousLogs = System.getProperty("satellite.logs.dir");
        SatelliteStateService previousState = SatelliteManager.getDefaultStateService();
        System.setProperty("satellite.logs.dir", temporaryDirectory.toString());
        SatelliteStateService state = new SatelliteStateService();
        SatelliteManager manager = new SatelliteManager(state);
        CommandService commands = new CommandService(manager, state);
        TelemetryProcessor.setStateService(state);
        AlertManager.setStateService(state);
        UDPReceiver receiver = new UDPReceiver(0);
        Thread udpThread = new Thread(receiver::run, "Heartbeat-Recovery-Test-UDP");
        ExecutorService handlers = Executors.newCachedThreadPool();
        AtomicInteger acceptedConnections = new AtomicInteger();
        AtomicReference<Throwable> acceptFailure = new AtomicReference<>();
        Thread acceptThread = null;
        AtomicReference<SatelliteClient> clientReference = new AtomicReference<>();

        try (ServerSocket tcpListener = new ServerSocket(0)) {
            tcpListener.setSoTimeout(250);
            udpThread.setDaemon(true);
            udpThread.start();
            assertTrue(receiver.awaitReady(3, TimeUnit.SECONDS));
            acceptThread = startAcceptor(tcpListener, handlers, manager, state, commands,
                    acceptedConnections, acceptFailure);

            SatelliteConfig config = new SatelliteConfig("SAT-01", "127.0.0.1",
                    tcpListener.getLocalPort(), receiver.boundPort());
            config.apply(100, SatelliteConfig.HEARTBEAT_INTERVAL, 20, 80, 80, 75, "SIMULATION");
            SatelliteClient client = SatelliteClient.forLocalSimulation(config);
            clientReference.set(client);
            client.start();
            await(() -> manager.isRegistered("SAT-01"), Duration.ofSeconds(4));
            Socket registeredSocket = manager.getSatellite("SAT-01");
            installOneHeartbeatFailure(client, config);

            client.startTransmissions();
            ScheduledFuture<?> failedHeartbeatTask = heartbeatTask(client);
            await(failedHeartbeatTask::isDone, Duration.ofSeconds(2));
            assertFalse(failedHeartbeatTask.isCancelled());
            assertThrows(java.util.concurrent.ExecutionException.class, failedHeartbeatTask::get);

            await(() -> state.getSatellite("SAT-01").lastTelemetryAt() != null,
                    Duration.ofSeconds(2));
            Instant firstTelemetry = state.getSatellite("SAT-01").lastTelemetryAt();
            await(() -> state.getSatellite("SAT-01").lastTelemetryAt().isAfter(firstTelemetry),
                    Duration.ofMillis(800));
            assertNull(state.getSatellite("SAT-01").lastHeartbeatAt());
            assertEquals("DEGRADED", state.getSatellite("SAT-01").status());
            assertTrue(client.isRunning());
            assertEquals(1, acceptedConnections.get());
            assertSame(registeredSocket, manager.getSatellite("SAT-01"));

            await(() -> client.heartbeatRecoveryCount() == 1 && client.isHeartbeatTransmissionActive(),
                    Duration.ofSeconds(4));
            await(() -> state.getSatellite("SAT-01").lastHeartbeatAt() != null,
                    Duration.ofSeconds(2));
            await(() -> "ONLINE".equals(state.getSatellite("SAT-01").status()),
                    Duration.ofSeconds(2));
            assertSame(registeredSocket, manager.getSatellite("SAT-01"));
            assertEquals(1, acceptedConnections.get());

            ScheduledFuture<?> heartbeatBeforePause = heartbeatTask(client);
            ScheduledExecutorService heartbeatSchedulerBeforePause = heartbeatScheduler(client);
            int scheduledTasksBeforePause = client.heartbeatTaskScheduleCount();
            for (int i = 0; i < 3; i++) {
                var pause = commands.send("SAT-01", "PAUSE");
                awaitCommand(state, pause.commandId());
                assertTrue(client.isTelemetryPaused());
                assertSame(heartbeatBeforePause, heartbeatTask(client));

                var resume = commands.send("SAT-01", "RESUME");
                awaitCommand(state, resume.commandId());
                assertFalse(client.isTelemetryPaused());
                assertSame(heartbeatBeforePause, heartbeatTask(client));
                assertSame(heartbeatSchedulerBeforePause, heartbeatScheduler(client));
            }
            assertEquals(scheduledTasksBeforePause, client.heartbeatTaskScheduleCount());

            Instant beforeConfigurationHeartbeat = state.getSatellite("SAT-01").lastHeartbeatAt();
            var configuration = new SatelliteStateService.SatelliteConfiguration(
                    100, SatelliteConfig.HEARTBEAT_INTERVAL, 20, 80, 80, 75, "SIMULATION");
            var configurationCommand = commands.updateConfig("SAT-01", configuration);
            awaitCommand(state, configurationCommand.commandId());
            await(() -> state.getSatellite("SAT-01").lastHeartbeatAt().isAfter(beforeConfigurationHeartbeat),
                    Duration.ofSeconds(4));
            assertEquals(configuration, state.getSatelliteConfiguration("SAT-01"));
            assertTrue(client.isHeartbeatTransmissionActive());
            ScheduledExecutorService failedScheduler = heartbeatScheduler(client);
            ScheduledFuture<?> taskBeforeSchedulerRestart = heartbeatTask(client);

            failedScheduler.shutdownNow();
            await(() -> !client.isHeartbeatTransmissionActive(), Duration.ofSeconds(1));
            Instant beforeSchedulerRecovery = state.getSatellite("SAT-01").lastHeartbeatAt();
            await(client::isHeartbeatTransmissionActive, Duration.ofSeconds(4));
            assertNotSame(failedScheduler, heartbeatScheduler(client));
            assertNotSame(taskBeforeSchedulerRestart, heartbeatTask(client));
            await(() -> state.getSatellite("SAT-01").lastHeartbeatAt().isAfter(beforeSchedulerRecovery),
                    Duration.ofSeconds(3));
            assertEquals("ONLINE", state.getSatellite("SAT-01").status());
            assertTrue(state.getSatellite("SAT-01").online());
            assertTrue(state.getSatellite("SAT-01").telemetryFresh());
            assertTrue(state.getSatellite("SAT-01").heartbeatFresh());
            assertSame(registeredSocket, manager.getSatellite("SAT-01"));
            assertEquals(1, acceptedConnections.get());
            assertNull(acceptFailure.get());
        } finally {
            if (clientReference.get() != null) clientReference.get().stop();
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

    private static void installOneHeartbeatFailure(SatelliteClient client, SatelliteConfig config) throws Exception {
        Field senderField = SatelliteClient.class.getDeclaredField("udpSender");
        senderField.setAccessible(true);
        ((UDPSender) senderField.get(client)).close();
        AtomicBoolean failOnce = new AtomicBoolean(true);
        senderField.set(client, new UDPSender(config) {
            @Override
            public void sendHeartbeat(String satelliteId) throws IOException {
                if (failOnce.compareAndSet(true, false)) throw new IllegalStateException("Injected heartbeat send failure");
                super.sendHeartbeat(satelliteId);
            }
        });
    }

    private static ScheduledFuture<?> heartbeatTask(SatelliteClient client) throws Exception {
        return (ScheduledFuture<?>) field(client, "heartbeatTask");
    }

    private static ScheduledExecutorService heartbeatScheduler(SatelliteClient client) throws Exception {
        return (ScheduledExecutorService) field(client, "heartbeatScheduler");
    }

    private static Object field(Object target, String name) throws Exception {
        Field value = target.getClass().getDeclaredField(name);
        value.setAccessible(true);
        return value.get(target);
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
                } catch (IOException error) {
                    if (!tcpListener.isClosed()) failure.compareAndSet(null, error);
                    return;
                }
            }
        }, "Heartbeat-Recovery-Test-TCP");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void awaitCommand(SatelliteStateService state, String commandId) throws Exception {
        await(() -> state.getCommands("SAT-01").stream().anyMatch(command ->
                command.commandId().equals(commandId) && "ACKNOWLEDGED".equals(command.status())),
                Duration.ofSeconds(4));
    }

    private static void await(java.util.function.BooleanSupplier condition, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), "Timed out waiting for heartbeat recovery test state");
    }

    private static void restoreLogs(String previousLogs) {
        if (previousLogs == null) System.clearProperty("satellite.logs.dir");
        else System.setProperty("satellite.logs.dir", previousLogs);
    }
}
