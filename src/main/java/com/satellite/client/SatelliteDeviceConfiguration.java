package com.satellite.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.regex.Pattern;

public record SatelliteDeviceConfiguration(
        String satelliteId,
        String groundStationIp,
        int tcpPort,
        int udpPort,
        String apiAddress) {

    private static final Pattern SATELLITE_ID = Pattern.compile("SAT-0[1-3]");
    private static final ObjectMapper JSON = new ObjectMapper();

    public static Path configurationPath() {
        String configuredPath = System.getProperty("satellite.device.config");
        if (configuredPath == null || configuredPath.isBlank()) configuredPath = System.getenv("SATELLITE_DEVICE_CONFIG_PATH");
        if (configuredPath != null && !configuredPath.isBlank()) return Path.of(configuredPath);
        String localAppData = System.getenv("LOCALAPPDATA");
        Path base = localAppData == null || localAppData.isBlank()
                ? Path.of(System.getProperty("user.home"), ".satellite-telemetry-monitor")
                : Path.of(localAppData, "SatelliteTelemetryMonitor");
        return base.resolve("device-config.json");
    }

    public static SatelliteDeviceConfiguration load(Path path) throws IOException {
        SatelliteDeviceConfiguration config = JSON.readValue(path.toFile(), SatelliteDeviceConfiguration.class);
        config.validate();
        return config;
    }

    public static SatelliteDeviceConfiguration load(Path path, String requestedId) throws IOException {
        SatelliteDeviceConfiguration config = load(path);
        if (requestedId != null && !requestedId.isBlank() && !requestedId.equals(config.satelliteId()))
            throw new IllegalArgumentException("Requested satellite ID does not match the saved device configuration");
        return config;
    }

    public SatelliteDeviceConfiguration validate() {
        if (satelliteId == null || !SATELLITE_ID.matcher(satelliteId).matches())
            throw new IllegalArgumentException("Satellite ID must be SAT-01, SAT-02 or SAT-03");
        if (!isLanIpv4(groundStationIp))
            throw new IllegalArgumentException("Ground Station address must be a LAN IPv4 address");
        if (tcpPort < 1 || tcpPort > 65535 || udpPort < 1 || udpPort > 65535)
            throw new IllegalArgumentException("TCP and UDP ports must be between 1 and 65535");
        if (apiAddress == null || apiAddress.isBlank())
            throw new IllegalArgumentException("Ground Station API address is required");
        URI apiUri;
        try {
            apiUri = URI.create(apiAddress);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Ground Station API address must be an HTTP URL", error);
        }
        if (!("http".equalsIgnoreCase(apiUri.getScheme()) || "https".equalsIgnoreCase(apiUri.getScheme()))
                || !groundStationIp.equals(apiUri.getHost()) || apiUri.getUserInfo() != null
                || (apiUri.getPath() != null && !apiUri.getPath().isEmpty() && !"/".equals(apiUri.getPath()))
                || apiUri.getQuery() != null || apiUri.getFragment() != null
                || (apiUri.getPort() != -1 && (apiUri.getPort() < 1 || apiUri.getPort() > 65535)))
            throw new IllegalArgumentException("Ground Station API address must use the configured IPv4 address and an HTTP port");
        return this;
    }

    public static boolean isLanIpv4(String address) {
        if (address == null) return false;
        String[] parts = address.split("\\.", -1);
        if (parts.length != 4) return false;
        int[] octets = new int[4];
        try {
            for (int i = 0; i < parts.length; i++) {
                if (parts[i].isEmpty() || (parts[i].length() > 1 && parts[i].startsWith("0"))) return false;
                octets[i] = Integer.parseInt(parts[i]);
                if (octets[i] < 0 || octets[i] > 255) return false;
            }
        } catch (NumberFormatException error) {
            return false;
        }
        return octets[0] == 10
                || (octets[0] == 172 && octets[1] >= 16 && octets[1] <= 31)
                || (octets[0] == 192 && octets[1] == 168);
    }
}
