package com.satellite.api;

import com.satellite.server.SatelliteStateService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Instant;
import java.util.Map;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@Validated
@RequestMapping("/api/v1/satellites")
public class SatelliteController {
    private final SatelliteStateService state;
    private final CommandService commands;
    public SatelliteController(SatelliteStateService state, CommandService commands) { this.state = state; this.commands = commands; }
    @GetMapping public Object list() { return Map.of("satellites", state.getSatellites()); }
    @GetMapping("/{id}") public Object detail(@PathVariable String id) { return Map.of("satellite", require(id)); }
    @GetMapping("/{id}/telemetry") public Object telemetry(@PathVariable String id,
            @RequestParam(required=false) @DateTimeFormat(iso=DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required=false) @DateTimeFormat(iso=DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required=false) String parameter, @RequestParam(defaultValue="1000") @Min(1) @Max(10000) int limit) {
        require(id);
        var current = new java.util.ArrayList<>(state.getTelemetryHistory(id, from, to, limit));
        current.addAll(state.getTelemetry(id, from, to, parameter, limit));
        var samples = current.stream().filter(sample -> parameter == null || sample.value(parameter) != null)
                .sorted(java.util.Comparator.comparing(SatelliteStateService.TelemetrySample::timestamp).reversed())
                .distinct().limit(limit).toList();
        return Map.of("satelliteId", id, "samples", samples);
    }
    @GetMapping("/{id}/configuration") public Object configuration(@PathVariable String id) { require(id); return Map.of("configuration", state.getSatelliteConfiguration(id)); }
    @PutMapping("/{id}/configuration") public Object updateConfiguration(@PathVariable String id, @Valid @RequestBody ConfigRequest body) {
        require(id);
        if (!Double.isFinite(body.minimumTemperature()) || !Double.isFinite(body.maximumTemperature())
                || !Double.isFinite(body.simulatedBatteryLevel()) || !Double.isFinite(body.simulatedSignalStrength()))
            throw new ApiException(400, "VALIDATION_ERROR", "Configuration values must be finite numbers");
        if (body.minimumTemperature() >= body.maximumTemperature())
            throw new ApiException(400, "VALIDATION_ERROR", "minimumTemperature must be lower than maximumTemperature");
        String mode = body.telemetryMode() == null
                ? state.getSatelliteConfiguration(id).telemetryMode() : body.telemetryMode();
        var config = new SatelliteStateService.SatelliteConfiguration(body.telemetryIntervalMs(), body.heartbeatIntervalMs(), body.minimumTemperature(), body.maximumTemperature(), body.simulatedBatteryLevel(), body.simulatedSignalStrength(), mode);
        return Map.of("command", commands.updateConfig(id, config), "requestedConfig", config);
    }
    @PostMapping("/{id}/telemetry/manual") public Object submitManualTelemetry(@PathVariable String id,
            @Valid @RequestBody ManualTelemetryRequest body) {
        require(id);
        if (!Double.isFinite(body.temperature()) || !Double.isFinite(body.battery())
                || !Double.isFinite(body.altitude()) || !Double.isFinite(body.velocity())
                || !Double.isFinite(body.signalStrength()))
            throw new ApiException(400, "VALIDATION_ERROR", "Telemetry values must be finite numbers");
        return Map.of("command", commands.submitManualTelemetry(id, body.temperature(), body.battery(),
                body.altitude(), body.velocity(), body.signalStrength()));
    }
    @PostMapping("/{id}/commands") public Object command(@PathVariable String id, @Valid @RequestBody CommandRequest body) {
        require(id); return Map.of("command", commands.send(id, body.command().toUpperCase(java.util.Locale.ROOT)));
    }
    private SatelliteStateService.SatelliteView require(String id) {
        var value = state.getSatellite(id); if (value == null) throw new ApiException(404, "SATELLITE_NOT_FOUND", "Satellite is not registered: " + id); return value;
    }
    public record ConfigRequest(@Min(100) @Max(60000) long telemetryIntervalMs, @Min(250) @Max(60000) long heartbeatIntervalMs,
        @jakarta.validation.constraints.DecimalMin("-100") @jakarta.validation.constraints.DecimalMax("150") double minimumTemperature,
        @jakarta.validation.constraints.DecimalMin("-100") @jakarta.validation.constraints.DecimalMax("150") double maximumTemperature,
        @Min(0) @Max(100) double simulatedBatteryLevel, @Min(0) @Max(100) double simulatedSignalStrength,
        @jakarta.validation.constraints.Pattern(regexp="(?i)MANUAL|SIMULATION") String telemetryMode) { }
    public record ManualTelemetryRequest(
        @jakarta.validation.constraints.NotNull @jakarta.validation.constraints.DecimalMin("-100") @jakarta.validation.constraints.DecimalMax("150") Double temperature,
        @jakarta.validation.constraints.NotNull @Min(0) @Max(100) Double battery,
        @jakarta.validation.constraints.NotNull @Min(0) @jakarta.validation.constraints.DecimalMax("100000") Double altitude,
        @jakarta.validation.constraints.NotNull @Min(0) @jakarta.validation.constraints.DecimalMax("100") Double velocity,
        @jakarta.validation.constraints.NotNull @Min(0) @Max(100) Double signalStrength) { }
    public record CommandRequest(@jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Pattern(regexp="(?i)STATUS|PAUSE|RESUME|RESTART") String command) { }
}
