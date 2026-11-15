
package com.satellite.server;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

public class TelemetryProcessor {

    private static volatile SatelliteStateService stateService = SatelliteManager.getDefaultStateService();

    public static void setStateService(SatelliteStateService service) { stateService = service; SatelliteManager.setDefaultStateService(service); }

    public static void process(String message) {
        process(message, null);
    }

    public static void process(String message, String sourceAddress) {

        try {
            JsonObject data = JsonParser
                    .parseString(message)
                    .getAsJsonObject();

            String type = getString(data, "type");
            String satelliteId = getString(data, "satelliteId");

            // Validate satellite ID format
            if (!satelliteId.matches("SAT-\\d{2}")) {
                System.out.println("Invalid satellite ID!");
                return;
            }

            SatelliteStateService.SatelliteView satellite = stateService.getSatellite(satelliteId);
            boolean sourceMatches = sourceAddress == null
                    || (satellite != null && sourceAddress.equals(remoteHost(satellite.remoteAddress())));
            if (satellite == null || !satellite.connected() || !sourceMatches) {
                System.out.println("Ignoring UDP packet from an unregistered satellite: " + satelliteId);
                return;
            }

            // Handle HEARTBEAT
            if ("HEARTBEAT".equals(type)) {
                stateService.heartbeat(satelliteId);
                System.out.println(satelliteId + " heartbeat received.");
                TelemetryLogger.logEvent(satelliteId, "HEARTBEAT_RECEIVED");
                return;
            }

            // Handle TELEMETRY only
            if (!"TELEMETRY".equals(type)) {
                System.out.println("Unknown message type: " + type);
                return;
            }

            // Extract required numeric values
            double temperature = getNumber(data, "temperature");
            double battery = getNumber(data, "battery");
            double altitude = getNumber(data, "altitude");
            double velocity = getNumber(data, "velocity");
            double signal = getNumber(data, "signalStrength");

            // Validate sensor ranges
            if (temperature < -100 || temperature > 150
                    || battery < 0 || battery > 100
                    || signal < 0 || signal > 100
                    || altitude < 0 || altitude > 100_000
                    || velocity < 0 || velocity > 100) {

                System.out.println("Invalid telemetry values!");
                return;
            }

            // Display telemetry
            System.out.println("===== SATELLITE DATA =====");
            System.out.println("Satellite: " + satelliteId);
            System.out.println("Temperature: " + temperature + " C");
            System.out.println("Battery: " + battery + "%");
            System.out.println("Altitude: " + altitude + " km");
            System.out.println("Velocity: " + velocity + " km/s");
            System.out.println("Signal: " + signal + "%");

            var sample = new SatelliteStateService.TelemetrySample(
                    java.time.Instant.now(), satelliteId, temperature, battery, altitude, velocity, signal);
            stateService.telemetry(sample);

            // Check temperature and battery alerts
            AlertManager.checkAlerts(
                    satelliteId,
                    temperature,
                    battery
            );

            TelemetryLogger.logEvent(satelliteId, "TELEMETRY_RECEIVED");

            // Save telemetry to CSV
            TelemetryLogger.logTelemetry(sample);

        } catch (RuntimeException e) {
            System.out.println(
                    "Invalid telemetry message: "
                    + e.getMessage()
            );
        }
    }

    private static String remoteHost(String address) {
        if (address == null) return null;
        int separator = address.lastIndexOf(':');
        return separator < 0 ? address : address.substring(0, separator);
    }

    // Read a required string field
    private static String getString(
            JsonObject data,
            String field) {

        JsonElement element = data.get(field);

        if (element == null
                || element.isJsonNull()
                || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isString()) {

            throw new IllegalArgumentException(
                    "Missing or invalid field: " + field
            );
        }

        return element.getAsString().trim();
    }

    // Read a required numeric field
    private static double getNumber(
            JsonObject data,
            String field) {

        JsonElement element = data.get(field);

        if (element == null
                || element.isJsonNull()
                || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isNumber()) {

            throw new IllegalArgumentException(
                    "Missing or invalid number: " + field
            );
        }

        double value = element.getAsDouble();

        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException(
                    "Invalid numeric value: " + field
            );
        }

        return value;
    }
}
