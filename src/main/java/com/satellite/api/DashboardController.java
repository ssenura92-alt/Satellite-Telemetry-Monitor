package com.satellite.api;

import com.satellite.server.SatelliteStateService;
import java.time.Instant;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class DashboardController {
    private final SatelliteStateService state;
    public DashboardController(SatelliteStateService state) { this.state = state; }
    @GetMapping("/dashboard") public Map<String,Object> dashboard() {
        var sats = state.getSatellites();
        long warnings = sats.stream().filter(s -> "DEGRADED".equals(s.status()) || "PAUSED".equals(s.status())
                || (s.latestTelemetry() != null && (s.latestTelemetry().battery() < 35 || s.latestTelemetry().temperature() > 70))).count();
        long degraded = sats.stream().filter(s -> "DEGRADED".equals(s.status())).count();
        long offline = sats.stream().filter(s -> "OFFLINE".equals(s.status())).count();
        long activeAlerts = state.getAlerts(null, null, null, null).stream()
                .filter(alert -> "OPEN".equalsIgnoreCase(alert.status())).count();
        var response = new java.util.LinkedHashMap<String, Object>();
        response.put("station", state.getConfiguration());
        response.put("counts", Map.of("registered", sats.size(), "online", state.onlineCount(), "warning", warnings,
                "degraded", degraded, "offline", offline, "activeAlerts", activeAlerts));
        response.put("lastTelemetryAt", sats.stream().map(SatelliteStateService.SatelliteView::lastTelemetryAt)
                .filter(java.util.Objects::nonNull).max(Instant::compareTo).orElse(null));
        response.put("satellites", sats);
        response.put("alerts", state.getAlerts(null, null, null, null));
        return response;
    }
}
