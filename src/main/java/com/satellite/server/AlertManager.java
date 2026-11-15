
package com.satellite.server;

import java.time.Instant;

public class AlertManager {

    private static volatile SatelliteStateService stateService = SatelliteManager.getDefaultStateService();
    private static volatile double minTemperature = -Double.MAX_VALUE;
    private static volatile double maxTemperature = 70;
    public static void setStateService(SatelliteStateService service) { stateService = service; }
    public static void setTemperatureThresholds(double min, double max) { minTemperature = min; maxTemperature = max; }

    public static void checkAlerts(
            String satelliteId,
            double temperature,
            double battery) {

        boolean hasAlert = false;
        Instant now = Instant.now();

        System.out.println("===== HEALTH MONITORING =====");

        // Check for high temperature
        if (temperature > maxTemperature || temperature < minTemperature) {

            System.out.println(
                "[WARNING] " + satelliteId
                + " - High Temperature: "
                + temperature + " C"
            );

            String eventId = SatelliteStateService.stableEventId(now, satelliteId, "HIGH_TEMPERATURE");
            boolean added = stateService.addAlertIfInactive("TEMPERATURE_OUT_OF_RANGE",
                    new SatelliteStateService.Alert(eventId, satelliteId, "TEMPERATURE_OUT_OF_RANGE", "WARNING",
                            "Temperature outside configured range: " + temperature + " C", "OPEN", now));
            if (added) TelemetryLogger.logEvent(satelliteId, "HIGH_TEMPERATURE", now);

            hasAlert = true;
        } else {
            stateService.clearAlertCondition(satelliteId, "TEMPERATURE_OUT_OF_RANGE");
        }

        // Check for low battery
        if (battery < 20) {

            System.out.println(
                "[WARNING] " + satelliteId
                + " - Low Battery: "
                + battery + "%"
            );

            String eventId = SatelliteStateService.stableEventId(now, satelliteId, "LOW_BATTERY");
            boolean added = stateService.addAlertIfInactive("LOW_BATTERY",
                    new SatelliteStateService.Alert(eventId, satelliteId, "LOW_BATTERY", "WARNING",
                            "Battery below 20%: " + battery, "OPEN", now));
            if (added) TelemetryLogger.logEvent(satelliteId, "LOW_BATTERY", now);

            hasAlert = true;
        } else {
            stateService.clearAlertCondition(satelliteId, "LOW_BATTERY");
        }

        // If no alerts, satellite is healthy
        if (!hasAlert) {

            System.out.println(
                "[HEALTHY] " + satelliteId
                + " - All systems normal"
            );
        }
    }
}
