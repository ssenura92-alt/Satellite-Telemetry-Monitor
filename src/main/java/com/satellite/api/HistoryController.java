package com.satellite.api;

import com.satellite.server.SatelliteStateService;
import com.satellite.server.TelemetryLogger;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.*;
import org.springframework.validation.annotation.Validated;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

@RestController
@Validated
@RequestMapping("/api/v1")
public class HistoryController {
    private final SatelliteStateService state;
    public HistoryController(SatelliteStateService state) { this.state = state; }
    @GetMapping("/alerts") public Object alerts(@RequestParam(required=false) String satelliteId,
            @RequestParam(required=false) String severity, @RequestParam(defaultValue="1000") int limit) {
        Instant clearedAt = latestAlertClearTimestamp();
        var unique = new LinkedHashMap<String, Object>();
        state.getAlerts(satelliteId, severity, null, null).forEach(alert -> unique.putIfAbsent(alert.id(), alert));
        TelemetryLogger.readCsv("events.csv", Math.max(1, Math.min(limit, 10000)),
                        row -> row.length >= 3 && (satelliteId == null || satelliteId.equals(row[1])))
                .stream()
                .filter(row -> row[2].equals("HIGH_TEMPERATURE") || row[2].equals("LOW_BATTERY"))
                .filter(row -> isAfterClear(row[0], clearedAt))
                .filter(row -> severity == null || "WARNING".equalsIgnoreCase(severity))
                .forEach(row -> {
                    String id = SatelliteStateService.stableEventId(row[0], row[1], row[2]);
                    unique.putIfAbsent(id, Map.of("id", id, "createdAt", row[0], "satelliteId", row[1], "type", row[2], "severity", "WARNING", "message", row[2].replace('_', ' '), "status", "OPEN"));
                });
        return Map.of("alerts", unique.values().stream().limit(Math.max(1, Math.min(limit, 10000))).toList());
    }

    @DeleteMapping("/alerts") public Object clearAlerts() {
        return Map.of("cleared", true, "clearedAt", state.clearAlerts());
    }

    private Instant latestAlertClearTimestamp() {
        Instant latest = state.getAlertsClearedAt();
        for (String[] row : TelemetryLogger.readCsv("events.csv", 10000,
                value -> value.length >= 3 && "alerts-cleared".equals(value[2]))) {
            try {
                Instant timestamp = Instant.parse(row[0]);
                if (latest == null || timestamp.isAfter(latest)) latest = timestamp;
            } catch (RuntimeException ignored) { }
        }
        return latest;
    }

    private static boolean isAfterClear(String timestamp, Instant clearedAt) {
        if (clearedAt == null) return true;
        try { return Instant.parse(timestamp).isAfter(clearedAt); }
        catch (RuntimeException ignored) { return false; }
    }
    @GetMapping("/events") public Object events(@RequestParam(required=false) String satelliteId,
            @RequestParam(defaultValue="1000") int limit) {
        var unique = new LinkedHashMap<String, Object>();
        state.getEvents(satelliteId, null, null).forEach(event -> {
            String id = eventId(event);
            var value = new LinkedHashMap<String, Object>();
            value.put("eventId", id);
            value.put("type", event.type());
            value.put("satelliteId", event.satelliteId());
            value.put("timestamp", event.timestamp());
            value.put("data", event.data());
            unique.putIfAbsent(id, value);
        });
        TelemetryLogger.readCsv("events.csv", Math.max(1, Math.min(limit, 10000)),
                        row -> row.length >= 3 && (satelliteId == null || satelliteId.equals(row[1])))
                .stream()
                .forEach(row -> {
                    String id = SatelliteStateService.stableEventId(row[0], row[1], row[2]);
                    unique.putIfAbsent(id, Map.of("eventId", id, "createdAt", row[0], "satelliteId", row[1], "type", row[2], "severity", "INFO"));
                });
        return Map.of("events", unique.values().stream().limit(Math.max(1, Math.min(limit, 10000))).toList());
    }

    private static String eventId(SatelliteStateService.StationEvent event) {
        if ("alert".equals(event.type()) && event.data() instanceof SatelliteStateService.Alert alert) return alert.id();
        if ("offline".equals(event.type())) return SatelliteStateService.stableEventId(event.timestamp(), event.satelliteId(), "SATELLITE_OFFLINE");
        return SatelliteStateService.stableEventId(event.timestamp(), event.satelliteId(), event.type());
    }

    @GetMapping("/commands") public Object commands(@RequestParam(required=false) String satelliteId) { return Map.of("commands", state.getCommands(satelliteId)); }
    @GetMapping("/commands/{id}") public Object command(@PathVariable String id) {
        return state.getCommands(null).stream().filter(c -> c.commandId().equals(id)).findFirst()
                .<Object>map(c -> Map.of("command", c)).orElseThrow(() -> new ApiException(404, "COMMAND_NOT_FOUND", "Command not found"));
    }
    @GetMapping("/telemetry/history") public Object telemetryHistory(@RequestParam String satelliteId,
            @RequestParam(defaultValue="1000") @Min(1) @Max(10000) int limit) {
        var samples = state.getTelemetryHistory(satelliteId, null, null, limit);
        return Map.of("satelliteId", satelliteId, "samples", samples);
    }
}
