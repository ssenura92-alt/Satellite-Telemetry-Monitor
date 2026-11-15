
package com.satellite.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

public class TelemetryLogger {
    private static final String TELEMETRY_HEADER = "timestamp,satelliteId,temperature,battery,altitude,velocity,signalStrength";

    public static synchronized void logEvent(String satelliteId, String event, String severity, String message) {
        writeEvent(satelliteId, event, message);
    }

    public static java.util.List<String[]> readCsv(String fileName, int limit) {
        return readCsv(fileName, limit, row -> true);
    }

    public static java.util.List<String[]> readCsv(String fileName, int limit, java.util.function.Predicate<String[]> filter) {
        Path file = logDirectory().resolve(fileName);
        if (!Files.exists(file)) return java.util.List.of();
        try (var lines = Files.lines(file, StandardCharsets.UTF_8)) {
            return lines.skip(1).filter(line -> !line.isBlank()).map(line -> line.split(",", -1))
                    .filter(filter).sorted((a, b) -> b[0].compareTo(a[0])).limit(Math.max(0, limit)).toList();
        } catch (IOException e) { return java.util.List.of(); }
    }

    // Save satellite readings
    public static synchronized void logTelemetry(
            String satelliteId,
            double temperature,
            double battery,
            double altitude,
            double velocity,
            double signal) {

        writeTelemetry(Instant.now(), satelliteId, temperature, battery, altitude, velocity, signal);
    }

    public static synchronized void logTelemetry(SatelliteStateService.TelemetrySample sample) {
        writeTelemetry(sample.timestamp(), sample.satelliteId(), sample.temperature(), sample.battery(),
                sample.altitude(), sample.velocity(), sample.signalStrength());
    }

    private static void writeTelemetry(Instant timestamp, String satelliteId, double temperature, double battery,
                                       double altitude, double velocity, double signal) {
        String row = timestamp + ","
                + satelliteId + ","
                + temperature + ","
                + battery + ","
                + altitude + ","
                + velocity + ","
                + signal;

        saveToFile("telemetry.csv", TELEMETRY_HEADER, row);
    }

    // Save important system events
    public static synchronized String logEvent(
            String satelliteId,
            String event) {
        return writeEvent(satelliteId, event, event, Instant.now());
    }

    public static synchronized String logEvent(String satelliteId, String event, Instant timestamp) {
        return writeEvent(satelliteId, event, event, timestamp);
    }

    public static synchronized String logEvent(SatelliteStateService stateService, String satelliteId,
            String event, Instant timestamp) {
        return writeEvent(stateService, satelliteId, event, event, timestamp);
    }

    private static String writeEvent(String satelliteId, String event, String data) {
        return writeEvent(satelliteId, event, data, Instant.now());
    }

    private static String writeEvent(String satelliteId, String event, String data, Instant timestamp) {
        return writeEvent(SatelliteManager.getDefaultStateService(), satelliteId, event, data, timestamp);
    }

    private static String writeEvent(SatelliteStateService stateService, String satelliteId, String event,
                                     String data, Instant timestamp) {
        String header = "timestamp,satelliteId,event";
        String safeEvent = event.replace(",", ";").replace("\n", " ");
        String row = timestamp + "," + satelliteId + "," + safeEvent;
        saveToFile("events.csv", header, row);
        stateService.recordEvent(new SatelliteStateService.StationEvent(safeEvent, satelliteId, timestamp, data));
        return SatelliteStateService.stableEventId(timestamp, satelliteId, safeEvent);
    }

    // Common file-writing method
    private static void saveToFile(
            String fileName,
            String header,
            String row) {

        try {
            Path directory = logDirectory();
            Files.createDirectories(directory);

            Path file = directory.resolve(fileName);

            boolean isNewFile =
                    Files.notExists(file) ||
                    Files.size(file) == 0;

            String content = "";

            if (isNewFile) {
                content += header + System.lineSeparator();
            }

            content += row + System.lineSeparator();

            Files.writeString(
                    file,
                    content,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            );

            System.out.println("Saved to: " + file);

        } catch (IOException e) {
            System.err.println(
                    "Logging error: " + e.getMessage()
            );
        }
    }

    private static Path logDirectory() {
        return Path.of(System.getProperty("satellite.logs.dir", "logs"));
    }
}
