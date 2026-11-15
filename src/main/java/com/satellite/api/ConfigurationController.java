package com.satellite.api;

import com.satellite.server.SatelliteActivityMonitor;
import com.satellite.server.SatelliteStateService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/configuration")
public class ConfigurationController {
    private final SatelliteStateService state;
    public ConfigurationController(SatelliteStateService state) { this.state = state; }
    @GetMapping public Object get() { return state.getConfiguration(); }
    @PutMapping public Object update(@Valid @RequestBody StationRequest req) {
        var old = state.getConfiguration();
        if (req.tcpPort() != old.tcpPort() || req.udpPort() != old.udpPort())
            throw new ApiException(409, "RESTART_REQUIRED", "Network port changes require restarting the Ground Station server");
        var next = new SatelliteStateService.StationConfiguration(req.stationId(), req.location(), req.tcpPort(), req.udpPort(), req.offlineTimeoutMs(), req.defaultTelemetryIntervalMs(), req.defaultHeartbeatIntervalMs());
        state.setStationConfiguration(next);
        SatelliteActivityMonitor.setTimeout(next.offlineTimeoutMs());
        return new UpdateResponse(next, false);
    }
    public record StationRequest(@jakarta.validation.constraints.NotBlank String stationId,
                                 @jakarta.validation.constraints.NotBlank String location,
                                 @Min(1) @Max(65535) int tcpPort, @Min(1) @Max(65535) int udpPort,
                                 @Min(1000) @Max(300000) long offlineTimeoutMs, @Min(100) @Max(60000) long defaultTelemetryIntervalMs,
                                 @Min(250) @Max(60000) long defaultHeartbeatIntervalMs) { }
    public record UpdateResponse(SatelliteStateService.StationConfiguration configuration, boolean restartRequired) { }
}
