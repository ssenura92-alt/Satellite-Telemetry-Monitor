package com.satellite.server;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.UUID;

public class SatelliteStateService {
    public static final long DEFAULT_OFFLINE_TIMEOUT_MS = 5_000;
    private static final int MAX_RECENT_TELEMETRY = 10_000;
    private static final int MAX_RECENT_ALERTS = 500;

    private final ConcurrentHashMap<String, SatelliteState> satellites = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Consumer<StationEvent>> listeners = new CopyOnWriteArrayList<>();
    private final Deque<CommandRecord> commands = new ArrayDeque<>();
    private final Deque<StationEvent> events = new ArrayDeque<>();
    private final Object commandLock = new Object();
    private volatile StationConfiguration configuration = StationConfiguration.defaults();
    private volatile long offlineTimeoutMs = DEFAULT_OFFLINE_TIMEOUT_MS;
    private volatile Instant alertsClearedAt;

    public void addListener(Consumer<StationEvent> listener) { listeners.add(listener); }
    public void removeListener(Consumer<StationEvent> listener) { listeners.remove(listener); }
    private void publish(String type, String satelliteId, Object data) {
        publish(type, satelliteId, Instant.now(), data);
    }
    private void publish(String type, String satelliteId, Instant timestamp, Object data) {
        StationEvent event = new StationEvent(type, satelliteId, timestamp, data);
        recordAndBroadcast(event);
    }
    private void recordAndBroadcast(StationEvent event) {
        synchronized (events) {
            events.addFirst(event);
            while (events.size() > 10_000) events.removeLast();
        }
        broadcast(event);
    }
    private void broadcast(StationEvent event) {
        for (Consumer<StationEvent> listener : listeners) {
            try { listener.accept(event); } catch (RuntimeException ignored) { }
        }
    }

    public void register(String id, String remoteAddress) {
        SatelliteState state = satellites.computeIfAbsent(id, SatelliteState::new);
        boolean recovered;
        synchronized (state) {
            String previous = state.publishedStatus;
            state.connected = true;
            state.telemetryPaused = false;
            state.remoteAddress = remoteAddress;
            state.publishedStatus = status(state, Instant.now());
            recovered = state.everActive && "OFFLINE".equals(previous) && !"OFFLINE".equals(state.publishedStatus);
            if (!"OFFLINE".equals(state.publishedStatus)) state.everActive = true;
        }
        if (!"OFFLINE".equals(state.publishedStatus)) clearAlertCondition(id, "COMMUNICATION_LOST");
        if (recovered) TelemetryLogger.logEvent(id, "ONLINE_AGAIN");
        publish("satellite", id, getSatellite(id));
    }

    public void disconnected(String id) {
        SatelliteState state = satellites.get(id);
        if (state == null) return;
        boolean changed;
        Instant now = Instant.now();
        synchronized (state) {
            String previous = state.publishedStatus;
            state.connected = false;
            state.publishedStatus = status(state, now);
            changed = !previous.equals(state.publishedStatus);
        }
        if (changed && state.hasCommunication()) recordCommunicationLost(state, now);
        publish("satellite", id, getSatellite(id));
    }

    public void heartbeat(String id) { heartbeat(id, Instant.now()); }

    public void heartbeat(String id, Instant now) {
        SatelliteState state = satellites.get(id);
        if (state == null) return;
        boolean changed;
        boolean recovered;
        synchronized (state) {
            if (!state.connected) return;
            String previous = state.publishedStatus;
            state.lastHeartbeatAt = now;
            updateLastSeen(state, now);
            state.publishedStatus = status(state, now);
            changed = !previous.equals(state.publishedStatus);
            recovered = state.everActive && "OFFLINE".equals(previous) && !"OFFLINE".equals(state.publishedStatus);
            if (!"OFFLINE".equals(state.publishedStatus)) state.everActive = true;
        }
        clearAlertCondition(id, "COMMUNICATION_LOST");
        if (recovered) TelemetryLogger.logEvent(id, "ONLINE_AGAIN", now);
        if (changed) publish("satellite", id, now, getSatellite(id));
        broadcast(new StationEvent("heartbeat", id, now, getSatellite(id)));
    }

    public void markOnline(String id, Instant now) {
        SatelliteState state = satellites.get(id);
        if (state == null) return;
        synchronized (state) { updateLastSeen(state, now); }
    }

    public void telemetry(TelemetrySample sample) {
        SatelliteState state = satellites.get(sample.satelliteId());
        if (state == null) return;
        boolean changed;
        boolean recovered;
        synchronized (state) {
            if (!state.connected) return;
            String previous = state.publishedStatus;
            state.latestTelemetry = sample;
            state.lastTelemetryAt = sample.timestamp();
            updateLastSeen(state, sample.timestamp());
            state.publishedStatus = status(state, sample.timestamp());
            changed = !previous.equals(state.publishedStatus);
            recovered = state.everActive && "OFFLINE".equals(previous) && !"OFFLINE".equals(state.publishedStatus);
            if (!"OFFLINE".equals(state.publishedStatus)) state.everActive = true;
            state.telemetry.addLast(sample);
            while (state.telemetry.size() > MAX_RECENT_TELEMETRY) state.telemetry.removeFirst();
        }
        clearAlertCondition(sample.satelliteId(), "COMMUNICATION_LOST");
        if (recovered) TelemetryLogger.logEvent(sample.satelliteId(), "ONLINE_AGAIN", sample.timestamp());
        if (changed) publish("satellite", sample.satelliteId(), sample.timestamp(), getSatellite(sample.satelliteId()));
        broadcast(new StationEvent("telemetry", sample.satelliteId(), sample.timestamp(), sample));
    }

    public boolean markOffline(String id, Instant now) {
        return markOffline(id, now, stableEventId(now, id, "SATELLITE_OFFLINE"));
    }

    public boolean markOffline(String id, Instant now, String eventId) {
        SatelliteState state = satellites.get(id);
        if (state == null) return false;
        boolean changed;
        synchronized (state) {
            String previous = state.publishedStatus;
            state.publishedStatus = status(state, now);
            changed = !"OFFLINE".equals(previous) && "OFFLINE".equals(state.publishedStatus);
        }
        if (changed) {
            recordCommunicationLost(state, now, eventId);
            publish("offline", id, now, getSatellite(id));
            publish("satellite", id, now, getSatellite(id));
        }
        return changed;
    }

    public List<LivenessTransition> refreshLiveness(Instant now) {
        List<LivenessTransition> transitions = new ArrayList<>();
        satellites.forEach((id, state) -> {
            String previous;
            String current;
            synchronized (state) {
                previous = state.publishedStatus;
                current = status(state, now);
                state.publishedStatus = current;
            }
            if (previous.equals(current)) return;
            transitions.add(new LivenessTransition(id, previous, current, now));
            if ("OFFLINE".equals(current)) recordCommunicationLost(state, now);
            else clearAlertCondition(id, "COMMUNICATION_LOST");
            publish("satellite", id, now, getSatellite(id));
            if ("OFFLINE".equals(current)) publish("offline", id, now, getSatellite(id));
        });
        return List.copyOf(transitions);
    }

    public void addAlert(Alert alert) {
        SatelliteState state = satellites.get(alert.satelliteId());
        if (state == null) return;
        synchronized (state) {
            if (!isAfterAlertClear(alert.createdAt())) return;
            if (state.alerts.stream().anyMatch(existing -> existing.id().equals(alert.id()))) return;
            appendAlert(state, alert);
        }
        publish("alert", alert.satelliteId(), alert);
    }

    public boolean addAlertIfInactive(String conditionKey, Alert alert) {
        SatelliteState state = satellites.get(alert.satelliteId());
        if (state == null) return false;
        synchronized (state) {
            if (!isAfterAlertClear(alert.createdAt())) return false;
            if (!state.activeAlertConditions.add(conditionKey)) return false;
            appendAlert(state, alert);
            state.activeAlerts.put(conditionKey, alert);
        }
        publish("alert", alert.satelliteId(), alert);
        return true;
    }

    public void clearAlertCondition(String satelliteId, String conditionKey) {
        SatelliteState state = satellites.get(satelliteId);
        if (state == null) return;
        Alert resolved = null;
        synchronized (state) {
            if (!state.activeAlertConditions.remove(conditionKey)) return;
            Alert active = state.activeAlerts.remove(conditionKey);
            if (active == null) return;
            resolved = new Alert(active.id(), active.satelliteId(), active.type(), active.severity(),
                    active.message(), "RESOLVED", active.createdAt());
            for (int i = 0; i < state.alerts.size(); i++) {
                if (state.alerts.get(i).id().equals(active.id())) {
                    state.alerts.set(i, resolved);
                    break;
                }
            }
        }
        publish("alert", satelliteId, resolved);
        TelemetryLogger.logEvent(this, satelliteId, "ALERT_RESOLVED_" + resolved.type(), Instant.now());
    }

    private void recordCommunicationLost(SatelliteState state, Instant now) {
        recordCommunicationLost(state, now,
                stableEventId(now, state.id, "SATELLITE_OFFLINE"));
    }

    private void recordCommunicationLost(SatelliteState state, Instant now, String eventId) {
        boolean added = addAlertIfInactive("COMMUNICATION_LOST",
                new Alert(eventId, state.id, "COMMUNICATION_LOST", "CRITICAL",
                        "No telemetry or heartbeat received within " + offlineTimeoutMs + " ms", "OPEN", now));
        if (added) TelemetryLogger.logEvent(this, state.id, "SATELLITE_OFFLINE", now);
    }

    private static void appendAlert(SatelliteState state, Alert alert) {
        state.alerts.add(alert);
        while (state.alerts.size() > MAX_RECENT_ALERTS) state.alerts.remove(0);
    }

    public void recordEvent(StationEvent event) {
        synchronized (events) {
            events.addFirst(event);
            while (events.size() > 10_000) events.removeLast();
        }
        StationEvent published = new StationEvent(event.type(), event.satelliteId(), event.timestamp(), event.data());
        for (Consumer<StationEvent> listener : listeners) {
            try { listener.accept(published); } catch (RuntimeException ignored) { }
        }
    }

    public List<SatelliteView> getSatellites() {
        return satellites.keySet().stream().sorted().map(this::getSatellite).toList();
    }

    public SatelliteView getSatellite(String id) {
        return getSatellite(id, Instant.now());
    }

    public SatelliteView getSatellite(String id, Instant now) {
        SatelliteState state = satellites.get(id);
        return state == null ? null : state.view(now, offlineTimeoutMs);
    }

    public List<TelemetrySample> getTelemetry(String id, Instant from, Instant to, String parameter, int limit) {
        SatelliteState state = satellites.get(id);
        List<TelemetrySample> source = new ArrayList<>();
        if (state != null) synchronized (state) { source.addAll(state.telemetry); }
        if (from != null) source.removeIf(v -> v.timestamp().isBefore(from));
        if (to != null) source.removeIf(v -> v.timestamp().isAfter(to));
        if (parameter != null && !parameter.isBlank()) {
            source.removeIf(v -> v.value(parameter) == null);
        }
        return source.stream().sorted(Comparator.comparing(TelemetrySample::timestamp).reversed()).limit(limit).toList();
    }

    public List<Alert> getAlerts(String satelliteId, String severity, Instant from, Instant to) {
        Instant clearedAt = alertsClearedAt;
        return getSatellites().stream().filter(s -> satelliteId == null || satelliteId.equals(s.id()))
                .flatMap(s -> s.alerts().stream()).filter(a -> severity == null || severity.equalsIgnoreCase(a.severity()))
                .filter(a -> clearedAt == null || a.createdAt().isAfter(clearedAt))
                .filter(a -> from == null || !a.createdAt().isBefore(from)).filter(a -> to == null || !a.createdAt().isAfter(to))
                .sorted(Comparator.comparing(Alert::createdAt).reversed()).toList();
    }

    public Instant clearAlerts() {
        Instant clearedAt = Instant.now();
        alertsClearedAt = clearedAt;
        for (SatelliteState state : satellites.values()) {
            synchronized (state) {
                state.alerts.removeIf(alert -> !alert.createdAt().isAfter(clearedAt));
            }
        }
        TelemetryLogger.logEvent(this, "STATION", "alerts-cleared", clearedAt);
        return clearedAt;
    }

    public Instant getAlertsClearedAt() { return alertsClearedAt; }

    private boolean isAfterAlertClear(Instant createdAt) {
        Instant clearedAt = alertsClearedAt;
        return clearedAt == null || createdAt.isAfter(clearedAt);
    }

    public List<StationEvent> getEvents(String satelliteId, Instant from, Instant to) {
        synchronized (events) {
            return events.stream().filter(e -> satelliteId == null || satelliteId.equals(e.satelliteId()))
                    .filter(e -> from == null || !e.timestamp().isBefore(from))
                    .filter(e -> to == null || !e.timestamp().isAfter(to)).toList();
        }
    }

    public void recordCommand(CommandRecord command) {
        synchronized (commandLock) {
            commands.removeIf(existing -> existing.commandId().equals(command.commandId()));
            commands.addFirst(command);
            while (commands.size() > 1_000) commands.removeLast();
        }
        publish("command", command.satelliteId(), command);
    }

    public static String stableEventId(String timestamp, String satelliteId, String type) {
        return UUID.nameUUIDFromBytes((timestamp + "\u0000" + satelliteId + "\u0000" + type)
                .getBytes(StandardCharsets.UTF_8)).toString();
    }

    public static String stableEventId(Instant timestamp, String satelliteId, String type) {
        return stableEventId(timestamp.toString(), satelliteId, type);
    }

    public List<CommandRecord> getCommands(String satelliteId) {
        synchronized (commandLock) {
            return commands.stream().filter(c -> satelliteId == null || satelliteId.equals(c.satelliteId())).toList();
        }
    }

    public StationConfiguration getConfiguration() { return configuration; }
    public void setConfiguration(StationConfiguration value) { setStationConfiguration(value); }
    public void setStationConfiguration(StationConfiguration value) {
        configuration = value;
        offlineTimeoutMs = value.offlineTimeoutMs();
        publish("configuration", null, value);
    }
    public List<TelemetrySample> getTelemetryHistory(String id, Instant from, Instant to, int limit) {
        return TelemetryLogger.readCsv("telemetry.csv", Math.max(1, Math.min(limit, 10000)),
                        r -> r.length >= 7 && id.equals(r[1]) && inRange(r[0], from, to)).stream()
                .map(r -> {
                    try { return new TelemetrySample(Instant.parse(r[0]), r[1], Double.parseDouble(r[2]), Double.parseDouble(r[3]), Double.parseDouble(r[4]), Double.parseDouble(r[5]), Double.parseDouble(r[6])); }
                    catch (RuntimeException e) { return null; }
                }).filter(java.util.Objects::nonNull)
                .filter(r -> from == null || !r.timestamp().isBefore(from)).filter(r -> to == null || !r.timestamp().isAfter(to))
                .limit(limit).toList();
    }
    private static boolean inRange(String timestamp, Instant from, Instant to) {
        try {
            Instant value = Instant.parse(timestamp);
            return (from == null || !value.isBefore(from)) && (to == null || !value.isAfter(to));
        } catch (RuntimeException e) { return false; }
    }
    public SatelliteConfiguration getSatelliteConfiguration(String id) {
        SatelliteState state = satellites.get(id); if (state == null) return null;
        synchronized (state) { return state.configuration; }
    }
    public void setSatelliteConfiguration(String id, SatelliteConfiguration value) {
        SatelliteState state = satellites.get(id); if (state == null) return;
        synchronized (state) { state.configuration = value; }
        publish("configuration", id, value);
    }
    public void setTelemetryPaused(String id, boolean paused) {
        SatelliteState state = satellites.get(id); if (state == null) return;
        synchronized (state) {
            if (state.telemetryPaused == paused) return;
            state.telemetryPaused = paused;
            state.publishedStatus = status(state, Instant.now());
        }
        publish("satellite", id, getSatellite(id));
    }
    public void setRecovering(String id, boolean recovering) {
        SatelliteState state = satellites.get(id); if (state == null) return;
        synchronized (state) {
            if (state.recovering == recovering) return;
            state.recovering = recovering;
        }
        publish("satellite", id, getSatellite(id));
    }
    public void setOfflineTimeout(long timeout) { offlineTimeoutMs = timeout; }
    public int registeredCount() { return satellites.size(); }
    public long onlineCount() { return getSatellites().stream().filter(SatelliteView::online).count(); }

    private static void updateLastSeen(SatelliteState state, Instant now) {
        if (state.lastSeenAt == null || now.isAfter(state.lastSeenAt)) state.lastSeenAt = now;
    }

    private boolean isFresh(Instant timestamp, Instant now) {
        return timestamp != null && !timestamp.isAfter(now)
                && now.toEpochMilli() - timestamp.toEpochMilli() < offlineTimeoutMs;
    }

    private String status(SatelliteState state, Instant now) {
        if (!state.connected) return "OFFLINE";
        boolean telemetryFresh = isFresh(state.lastTelemetryAt, now);
        boolean heartbeatFresh = isFresh(state.lastHeartbeatAt, now);
        if (state.telemetryPaused && heartbeatFresh) return "PAUSED";
        if (telemetryFresh && heartbeatFresh) return "ONLINE";
        if (telemetryFresh || heartbeatFresh) return "DEGRADED";
        return "OFFLINE";
    }

    private static final class SatelliteState {
        final String id;
        boolean connected;
        boolean online;
        boolean everActive;
        boolean recovering;
        String remoteAddress;
        Instant lastSeenAt;
        Instant lastTelemetryAt;
        Instant lastHeartbeatAt;
        TelemetrySample latestTelemetry;
        boolean telemetryPaused;
        String publishedStatus = "OFFLINE";
        final Deque<TelemetrySample> telemetry = new ArrayDeque<>();
        final List<Alert> alerts = new ArrayList<>();
        final java.util.Set<String> activeAlertConditions = new java.util.HashSet<>();
        final java.util.Map<String, Alert> activeAlerts = new java.util.HashMap<>();
        SatelliteConfiguration configuration = SatelliteConfiguration.defaults();
        SatelliteState(String id) { this.id = id; }
        boolean hasCommunication() { return lastTelemetryAt != null || lastHeartbeatAt != null; }
        SatelliteView view(Instant now, long offlineTimeoutMs) {
            synchronized (this) {
                boolean telemetryFresh = lastTelemetryAt != null && !lastTelemetryAt.isAfter(now)
                        && now.toEpochMilli() - lastTelemetryAt.toEpochMilli() < offlineTimeoutMs;
                boolean heartbeatFresh = lastHeartbeatAt != null && !lastHeartbeatAt.isAfter(now)
                        && now.toEpochMilli() - lastHeartbeatAt.toEpochMilli() < offlineTimeoutMs;
                String currentStatus = !connected || (!telemetryFresh && !heartbeatFresh) ? "OFFLINE"
                        : telemetryPaused && heartbeatFresh ? "PAUSED"
                        : telemetryFresh && heartbeatFresh ? "ONLINE" : "DEGRADED";
                return new SatelliteView(id, connected, "ONLINE".equals(currentStatus), currentStatus,
                        telemetryFresh, heartbeatFresh, remoteAddress, lastSeenAt, lastTelemetryAt,
                        lastHeartbeatAt, latestTelemetry, configuration, List.copyOf(alerts), telemetryPaused, recovering);
            }
        }
    }

    public record TelemetrySample(Instant timestamp, String satelliteId, double temperature, double battery,
                                 double altitude, double velocity, double signalStrength) {
        public TelemetrySample {
            if (timestamp == null || satelliteId == null || satelliteId.isBlank()
                    || !Double.isFinite(temperature) || temperature < -100 || temperature > 150
                    || !Double.isFinite(battery) || battery < 0 || battery > 100
                    || !Double.isFinite(altitude) || altitude < 0 || altitude > 100_000
                    || !Double.isFinite(velocity) || velocity < 0 || velocity > 100
                    || !Double.isFinite(signalStrength) || signalStrength < 0 || signalStrength > 100)
                throw new IllegalArgumentException("Telemetry values are outside the allowed ranges");
        }
        public Double value(String parameter) {
            return switch (parameter.toLowerCase()) {
                case "temperature" -> temperature; case "battery" -> battery; case "altitude" -> altitude;
                case "velocity" -> velocity; case "signal", "signalstrength" -> signalStrength; default -> null;
            };
        }
    }
    public record Alert(String id, String satelliteId, String type, String severity, String message,
                        String status, Instant createdAt) { }
    public record SatelliteConfiguration(long telemetryIntervalMs, long heartbeatIntervalMs,
                                         double minimumTemperature, double maximumTemperature,
                                         double simulatedBatteryLevel, double simulatedSignalStrength, String telemetryMode) {
        public SatelliteConfiguration(long telemetryIntervalMs, long heartbeatIntervalMs, double minimumTemperature,
                double maximumTemperature, double simulatedBatteryLevel, double simulatedSignalStrength) {
            this(telemetryIntervalMs, heartbeatIntervalMs, minimumTemperature, maximumTemperature,
                    simulatedBatteryLevel, simulatedSignalStrength, "MANUAL");
        }
        public SatelliteConfiguration {
            telemetryMode = telemetryMode == null || telemetryMode.isBlank() ? "MANUAL" : telemetryMode.toUpperCase(java.util.Locale.ROOT);
            if (!"MANUAL".equals(telemetryMode) && !"SIMULATION".equals(telemetryMode))
                throw new IllegalArgumentException("telemetryMode must be MANUAL or SIMULATION");
        }
        public static SatelliteConfiguration defaults() { return defaults("MANUAL"); }
        public static SatelliteConfiguration defaults(String telemetryMode) { return new SatelliteConfiguration(1_000, 2_000, 20, 80, 80, 75, telemetryMode); }
    }
    public record SatelliteView(String id, boolean connected, boolean online, String status,
                                boolean telemetryFresh, boolean heartbeatFresh, String remoteAddress,
                                Instant lastSeenAt, Instant lastTelemetryAt, Instant lastHeartbeatAt,
                                TelemetrySample latestTelemetry, SatelliteConfiguration configuration,
                                List<Alert> alerts, boolean telemetryPaused, boolean recovering) { }
    public record LivenessTransition(String satelliteId, String previousStatus, String status, Instant timestamp) { }
    public record StationConfiguration(String stationId, String location, int tcpPort, int udpPort,
                                       long offlineTimeoutMs, long defaultTelemetryIntervalMs,
                                       long defaultHeartbeatIntervalMs) {
        public static StationConfiguration defaults() { return new StationConfiguration("GS-EU-01", "Darmstadt, DE", 6000, 5001, DEFAULT_OFFLINE_TIMEOUT_MS, 1_000, 2_000); }
    }
    public record CommandRecord(String commandId, String satelliteId, String command, String status,
                                String ackStatus, Instant requestedAt, Instant completedAt, String error) { }
    public record StationEvent(String type, String satelliteId, Instant timestamp, Object data) { }
}
