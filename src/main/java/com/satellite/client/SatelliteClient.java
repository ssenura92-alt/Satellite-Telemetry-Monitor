
package com.satellite.client;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

public class SatelliteClient {

    private final SatelliteConfig config;
    private final TelemetryGenerator telemetryGenerator;
    private final boolean allowLoopback;
    private final boolean deferTransmissionUntilRegistered;
    private static final System.Logger LOGGER = System.getLogger(SatelliteClient.class.getName());
    private static final long HEARTBEAT_STALL_TIMEOUT_MS = 5_000;

    private Socket socket;
    private UDPSender udpSender;
    private CommandListener commandListener;
    private volatile Thread commandListenerThread;
    private ScheduledExecutorService telemetryScheduler;
    private ScheduledExecutorService heartbeatScheduler;
    private ScheduledExecutorService heartbeatRecoveryScheduler;
    private volatile java.util.concurrent.ScheduledFuture<?> telemetryTask;
    private volatile java.util.concurrent.ScheduledFuture<?> heartbeatTask;
    private volatile java.util.concurrent.ScheduledFuture<?> heartbeatRecoveryTask;
    private volatile java.time.Instant heartbeatTaskScheduledAt;
    private volatile java.time.Instant lastHeartbeatSentAt;
    private volatile java.time.Instant lastHeartbeatRecoveryAt;
    private int heartbeatTaskScheduleCount;
    private int heartbeatRecoveryCount;

    private volatile boolean running;
    private volatile boolean telemetryPaused;
    private volatile boolean transmissionsStarted;
    private volatile ObjectNode lastTelemetry;

    public SatelliteClient(String satelliteId) {
        this(new SatelliteConfig(satelliteId), false, false);
    }

    public SatelliteClient(SatelliteDeviceConfiguration deviceConfiguration) {
        this(new SatelliteConfig(deviceConfiguration), false, false);
    }

    public SatelliteClient(SatelliteConfig config) {
        this(config, false, false);
    }

    private SatelliteClient(SatelliteConfig config, boolean allowLoopback, boolean deferTransmissionUntilRegistered) {
        this.config = config;
        this.allowLoopback = allowLoopback;
        this.deferTransmissionUntilRegistered = deferTransmissionUntilRegistered;
        this.telemetryGenerator = new TelemetryGenerator(config.getSatelliteId(), config);
    }

    public static SatelliteClient forLocalSimulation(SatelliteConfig config) {
        return new SatelliteClient(config, true, true);
    }

    public synchronized void start() {
        if (running) return;
        if (!SatelliteDeviceConfiguration.isLanIpv4(config.getGroundStationHost()) && !isAllowedLoopbackHost()) {
            System.err.println("Satellite device configuration is missing or invalid. Configure a Ground Station LAN IPv4 address before starting the client.");
            return;
        }
        try {
            socket = new Socket(
                    config.getGroundStationHost(),
                    config.getTcpPort()
            );

            System.out.println(
                    config.getSatelliteId()
                    + " connected to Ground Station."
            );

            registerSatellite();

            udpSender = new UDPSender(config);

            telemetryScheduler = Executors.newSingleThreadScheduledExecutor(namedThreadFactory("TelemetryScheduler"));
            heartbeatScheduler = newHeartbeatScheduler();
            heartbeatRecoveryScheduler = newHeartbeatRecoveryScheduler();

            commandListener =
                    new CommandListener(socket, this);

            running = true;

            startCommandListener();
            if (!deferTransmissionUntilRegistered) startTransmissions();

            System.out.println(
                    config.getSatelliteId() + " client started in " + config.getTelemetryMode() + " mode."
            );

        } catch (IOException e) {
            System.err.println(
                    "Satellite connection error: " + e.getMessage()
            );
            stop();
        }
    }

    private boolean isAllowedLoopbackHost() {
        if (!allowLoopback) return false;
        try {
            return InetAddress.getByName(config.getGroundStationHost()).isLoopbackAddress();
        } catch (IOException e) {
            return false;
        }
    }

    private void registerSatellite() throws IOException {
        ObjectMapper objectMapper = new ObjectMapper();

        ObjectNode registration = objectMapper.createObjectNode();
        registration.put("type", "REGISTER");
        registration.put("satelliteId", config.getSatelliteId());

        PrintWriter writer = new PrintWriter(
                socket.getOutputStream(),
                true,
                StandardCharsets.UTF_8
        );

        writer.println(objectMapper.writeValueAsString(registration));

        if (writer.checkError()) {
            throw new IOException("Satellite registration failed.");
        }

        System.out.println(
                config.getSatelliteId() + " registration message sent."
        );
    }

    private void startCommandListener() {
        Thread commandThread = new Thread(commandListener);

        commandThread.setName(
                config.getSatelliteId() + "-CommandListener"
        );

        commandListenerThread = commandThread;
        commandThread.start();
    }

    private void startTelemetryTransmission() {
        if (telemetryPaused || !"SIMULATION".equals(config.getTelemetryMode())
                || telemetryScheduler == null || telemetryScheduler.isShutdown()
                || (telemetryTask != null && !telemetryTask.isDone())) return;
        telemetryTask = telemetryScheduler.scheduleAtFixedRate(() -> {
            synchronized (SatelliteClient.this) {
                if (!running || telemetryPaused || !"SIMULATION".equals(config.getTelemetryMode())) return;
                try {
                    ObjectNode telemetry = telemetryGenerator.generateTelemetry();
                    lastTelemetry = telemetry.deepCopy();
                    udpSender.sendTelemetry(telemetry);
                    System.out.println(config.getSatelliteId() + " telemetry sent: " + telemetry);
                } catch (IOException e) {
                    System.err.println("Telemetry error: " + e.getMessage());
                }
            }

        }, 0, config.getTelemetryInterval(),
                TimeUnit.MILLISECONDS);
    }

    private synchronized boolean startHeartbeatTransmission() {
        if (!running || !transmissionsStarted || !ensureHeartbeatScheduler()) return false;
        if (isHeartbeatTransmissionActive()) return true;
        long intervalMs = config.getHeartbeatInterval();
        LOGGER.log(System.Logger.Level.INFO, "[{0}] scheduling heartbeat transmission every {1} ms",
                config.getSatelliteId(), intervalMs);
        heartbeatTaskScheduledAt = java.time.Instant.now();
        try {
            heartbeatTask = heartbeatScheduler.scheduleWithFixedDelay(this::transmitHeartbeat, 0,
                    intervalMs, TimeUnit.MILLISECONDS);
            heartbeatTaskScheduleCount++;
            return true;
        } catch (RejectedExecutionException error) {
            heartbeatTask = null;
            LOGGER.log(System.Logger.Level.ERROR,
                    "[" + config.getSatelliteId() + "] heartbeat scheduling failed", error);
            return false;
        }
    }

    private void transmitHeartbeat() {
        if (!running) return;
        String satelliteId = config.getSatelliteId();
        LOGGER.log(System.Logger.Level.DEBUG, "[{0}] heartbeat task executing", satelliteId);
        try {
            udpSender.sendHeartbeat(satelliteId);
            lastHeartbeatSentAt = java.time.Instant.now();
            LOGGER.log(System.Logger.Level.DEBUG, "[{0}] heartbeat datagram transmitted", satelliteId);
            System.out.println(satelliteId + " heartbeat sent.");
        } catch (Exception error) {
            LOGGER.log(System.Logger.Level.ERROR,
                    "[" + satelliteId + "] heartbeat transmission failed; recurring task will stop for recovery", error);
            throw new HeartbeatTransmissionException(satelliteId, error);
        }
    }

    private void cancelHeartbeatTransmission(String reason) {
        java.util.concurrent.ScheduledFuture<?> task = heartbeatTask;
        if (task == null) return;
        boolean cancelled = task.cancel(false);
        LOGGER.log(System.Logger.Level.INFO,
                "[{0}] heartbeat task cancelled ({1}): cancelled={2}, done={3}, previouslyCancelled={4}",
                config.getSatelliteId(), reason, cancelled, task.isDone(), task.isCancelled());
        heartbeatTask = null;
    }

    private ScheduledExecutorService newHeartbeatScheduler() {
        return Executors.newSingleThreadScheduledExecutor(namedThreadFactory("HeartbeatScheduler"));
    }

    private ScheduledExecutorService newHeartbeatRecoveryScheduler() {
        return Executors.newSingleThreadScheduledExecutor(namedThreadFactory("HeartbeatRecovery"));
    }

    private boolean ensureHeartbeatScheduler() {
        ScheduledExecutorService current = heartbeatScheduler;
        if (current != null && !current.isShutdown() && !current.isTerminated()) return true;
        if (current != null) {
            current.shutdownNow();
            try {
                if (!current.awaitTermination(250, TimeUnit.MILLISECONDS)) {
                    LOGGER.log(System.Logger.Level.WARNING,
                            "[{0}] waiting for terminated heartbeat scheduler before replacement",
                            config.getSatelliteId());
                    return false;
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        heartbeatScheduler = newHeartbeatScheduler();
        LOGGER.log(System.Logger.Level.INFO, "[{0}] created replacement heartbeat scheduler",
                config.getSatelliteId());
        return true;
    }

    private synchronized void startHeartbeatRecoveryMonitor() {
        if (!running || !transmissionsStarted) return;
        if (heartbeatRecoveryScheduler == null || heartbeatRecoveryScheduler.isShutdown()
                || heartbeatRecoveryScheduler.isTerminated()) {
            heartbeatRecoveryScheduler = newHeartbeatRecoveryScheduler();
            heartbeatRecoveryTask = null;
        }
        if (heartbeatRecoveryTask != null && !heartbeatRecoveryTask.isCancelled()
                && !heartbeatRecoveryTask.isDone()) return;
        try {
            heartbeatRecoveryTask = heartbeatRecoveryScheduler.scheduleWithFixedDelay(
                    this::checkHeartbeatTransmission, 1, 1, TimeUnit.SECONDS);
        } catch (RejectedExecutionException error) {
            LOGGER.log(System.Logger.Level.ERROR,
                    "[" + config.getSatelliteId() + "] heartbeat recovery monitor scheduling failed", error);
        }
    }

    private void checkHeartbeatTransmission() {
        try {
            recoverHeartbeatTransmissionIfNeeded("heartbeat task is inactive or stalled", false);
        } catch (RuntimeException error) {
            LOGGER.log(System.Logger.Level.ERROR,
                    "[" + config.getSatelliteId() + "] heartbeat recovery check failed", error);
        }
    }

    public synchronized boolean recoverHeartbeatTransmissionIfNeeded(String reason, boolean force) {
        if (!running || !transmissionsStarted) return false;
        java.util.concurrent.ScheduledFuture<?> task = heartbeatTask;
        boolean schedulerInactive = heartbeatScheduler == null || heartbeatScheduler.isShutdown()
                || heartbeatScheduler.isTerminated();
        boolean taskInactive = task == null || task.isCancelled() || task.isDone();
        long silenceLimitMs = Math.max(HEARTBEAT_STALL_TIMEOUT_MS,
                config.getHeartbeatInterval() * 2 + config.getHeartbeatInterval() / 2);
        java.time.Instant lastSuccess = lastHeartbeatSentAt;
        java.time.Instant lastScheduled = heartbeatTaskScheduledAt;
        java.time.Instant now = java.time.Instant.now();
        long lastTransmissionAge = lastSuccess == null
                ? (lastScheduled == null ? Long.MAX_VALUE : now.toEpochMilli() - lastScheduled.toEpochMilli())
                : now.toEpochMilli() - lastSuccess.toEpochMilli();
        boolean transmissionStalled = lastTransmissionAge >= silenceLimitMs;
        if (!force && !schedulerInactive && !taskInactive && !transmissionStalled) return false;
        if (force && lastHeartbeatRecoveryAt != null
                && now.toEpochMilli() - lastHeartbeatRecoveryAt.toEpochMilli() < HEARTBEAT_STALL_TIMEOUT_MS)
            return false;

        Throwable failure = heartbeatTaskFailure(task);
        LOGGER.log(System.Logger.Level.WARNING,
                "[" + config.getSatelliteId() + "] recovering heartbeat transmission: " + reason
                        + "; taskDone=" + (task != null && task.isDone())
                        + ", taskCancelled=" + (task != null && task.isCancelled())
                        + ", schedulerShutdown=" + (heartbeatScheduler != null && heartbeatScheduler.isShutdown())
                        + ", schedulerTerminated=" + (heartbeatScheduler != null && heartbeatScheduler.isTerminated())
                        + (failure == null ? "" : ", taskFailure=" + failure), failure);

        cancelHeartbeatTransmission("heartbeat recovery: " + reason);
        if (!ensureHeartbeatScheduler()) return false;
        lastHeartbeatRecoveryAt = now;
        if (!startHeartbeatTransmission()) return false;
        heartbeatRecoveryCount++;
        LOGGER.log(System.Logger.Level.INFO, "[{0}] heartbeat transmission recovery #{1} scheduled",
                config.getSatelliteId(), heartbeatRecoveryCount);
        return true;
    }

    private static Throwable heartbeatTaskFailure(java.util.concurrent.ScheduledFuture<?> task) {
        if (task == null || !task.isDone() || task.isCancelled()) return null;
        try {
            task.get();
            return null;
        } catch (ExecutionException error) {
            return error.getCause() == null ? error : error.getCause();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return error;
        } catch (java.util.concurrent.CancellationException ignored) {
            return null;
        }
    }

    synchronized int heartbeatTaskScheduleCount() { return heartbeatTaskScheduleCount; }
    synchronized int heartbeatRecoveryCount() { return heartbeatRecoveryCount; }

    private static final class HeartbeatTransmissionException extends RuntimeException {
        private HeartbeatTransmissionException(String satelliteId, Exception cause) {
            super("Heartbeat transmission failed for " + satelliteId, cause);
        }
    }

    private ThreadFactory namedThreadFactory(String role) {
        return runnable -> {
            Thread thread = new Thread(runnable, config.getSatelliteId() + "-" + role);
            thread.setDaemon(false);
            return thread;
        };
    }

    public String getSatelliteId() {
        return config.getSatelliteId();
    }

    public boolean isRunning() {
        Thread listener = commandListenerThread;
        return running && socket != null && !socket.isClosed() && listener != null && listener.isAlive();
    }

    public boolean isHeartbeatTransmissionActive() {
        java.util.concurrent.ScheduledFuture<?> task = heartbeatTask;
        return running && heartbeatScheduler != null && !heartbeatScheduler.isShutdown()
                && !heartbeatScheduler.isTerminated() && task != null && !task.isCancelled() && !task.isDone();
    }

    public boolean isTelemetryTransmissionActive() {
        java.util.concurrent.ScheduledFuture<?> task = telemetryTask;
        return running && telemetryScheduler != null && !telemetryScheduler.isShutdown()
                && task != null && !task.isCancelled() && !task.isDone();
    }

    public void commandConnectionClosed() { stop(); }

    public synchronized void startTransmissions() {
        if (!running || telemetryScheduler == null || telemetryScheduler.isShutdown()
                || transmissionsStarted) return;
        transmissionsStarted = true;
        startTelemetryTransmission();
        startHeartbeatTransmission();
        startHeartbeatRecoveryMonitor();
    }

    public synchronized void pauseTelemetry() {
        if (telemetryPaused) return;
        telemetryPaused = true;
        if (telemetryTask != null) {
            telemetryTask.cancel(false);
            telemetryTask = null;
        }
    }

    public synchronized void resumeTelemetry() {
        if (!telemetryPaused) return;
        telemetryPaused = false;
        if (transmissionsStarted && telemetryScheduler != null && !telemetryScheduler.isShutdown()) startTelemetryTransmission();
    }

    public synchronized void applyConfiguration(long telemetryInterval, long heartbeatInterval,
            double minimumTemperature, double maximumTemperature, double battery, double signal) {
        config.apply(telemetryInterval, heartbeatInterval, minimumTemperature, maximumTemperature, battery, signal);
        restartScheduledTasks();
    }

    public synchronized void applyConfiguration(long telemetryInterval, long heartbeatInterval,
            double minimumTemperature, double maximumTemperature, double battery, double signal, String telemetryMode) {
        config.apply(telemetryInterval, heartbeatInterval, minimumTemperature, maximumTemperature, battery, signal, telemetryMode);
        restartScheduledTasks();
    }

    public synchronized void submitManualTelemetry(JsonNode values) throws IOException {
        if (telemetryPaused) throw new IllegalStateException("Telemetry is paused");
        if (!"MANUAL".equals(config.getTelemetryMode()))
            throw new IllegalStateException("Manual telemetry can only be submitted in MANUAL mode");
        double temperature = requiredNumber(values, "temperature");
        double battery = requiredNumber(values, "battery");
        double altitude = requiredNumber(values, "altitude");
        double velocity = requiredNumber(values, "velocity");
        double signal = requiredNumber(values, "signalStrength");
        if (temperature < -100 || temperature > 150 || battery < 0 || battery > 100
                || altitude < 0 || altitude > 100_000 || velocity < 0 || velocity > 100
                || signal < 0 || signal > 100)
            throw new IllegalArgumentException("Manual telemetry values are outside the allowed ranges");
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode telemetry = mapper.createObjectNode();
        telemetry.put("type", "TELEMETRY");
        telemetry.put("satelliteId", config.getSatelliteId());
        telemetry.put("temperature", temperature);
        telemetry.put("battery", battery);
        telemetry.put("altitude", altitude);
        telemetry.put("velocity", velocity);
        telemetry.put("signalStrength", signal);
        lastTelemetry = telemetry.deepCopy();
        udpSender.sendTelemetry(telemetry);
    }

    private static double requiredNumber(JsonNode values, String field) {
        JsonNode value = values.path(field);
        if (!value.isNumber() || !Double.isFinite(value.asDouble()))
            throw new IllegalArgumentException("Missing or invalid telemetry value: " + field);
        return value.asDouble();
    }

    public String getTelemetryMode() { return config.getTelemetryMode(); }
    public boolean isTelemetryPaused() { return telemetryPaused; }

    public synchronized void restartSimulation() {
        config.reset();
        telemetryPaused = false;
        restartScheduledTasks();
    }

    private void restartScheduledTasks() {
        if (transmissionsStarted) {
            if (telemetryScheduler != null && !telemetryScheduler.isShutdown()) {
                if (telemetryTask != null) telemetryTask.cancel(false);
                telemetryTask = null;
                startTelemetryTransmission();
            }
            cancelHeartbeatTransmission("configuration update");
            startHeartbeatTransmission();
            startHeartbeatRecoveryMonitor();
        }
    }

    public synchronized void stop() {
        running = false;
        transmissionsStarted = false;
        cancelHeartbeatTransmission("client stop");

        if (telemetryScheduler != null) telemetryScheduler.shutdownNow();
        if (heartbeatScheduler != null) heartbeatScheduler.shutdownNow();
        if (heartbeatRecoveryTask != null) heartbeatRecoveryTask.cancel(false);
        if (heartbeatRecoveryScheduler != null) heartbeatRecoveryScheduler.shutdownNow();

        if (udpSender != null) {
            udpSender.close();
        }

        try {
            if (socket != null && !socket.isClosed()) {
                socket.close();
            }
        } catch (IOException e) {
            System.err.println(
                    "Error closing satellite connection: "
                    + e.getMessage()
            );
        }

        System.out.println(
                config.getSatelliteId() + " simulation stopped."
        );
    }

    public static void main(String[] args) {
        SatelliteDeviceConfiguration deviceConfiguration;
        try {
            deviceConfiguration = SatelliteDeviceConfiguration.load(
                    SatelliteDeviceConfiguration.configurationPath(), args.length > 0 ? args[0] : null);
        } catch (Exception error) {
            System.err.println("Cannot start Satellite Client: " + error.getMessage());
            return;
        }

        SatelliteClient satellite = new SatelliteClient(deviceConfiguration);

        Runtime.getRuntime().addShutdownHook(
                new Thread(satellite::stop)
        );

        satellite.start();
        if (!satellite.isRunning()) {
            System.err.println("Satellite client did not connect. Check the Ground Station address and TCP port.");
            System.exit(1);
        }
    }
}
