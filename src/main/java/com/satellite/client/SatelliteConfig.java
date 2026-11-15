
package com.satellite.client;

public class SatelliteConfig {

    public static final int TCP_PORT = 6000;

    public static final int UDP_PORT = 5001;

    public static final long TELEMETRY_INTERVAL = 1000;

    public static final long HEARTBEAT_INTERVAL = 2000;

    private final String satelliteId;
    private final String groundStationHost;
    private final int tcpPort;
    private final int udpPort;
    private volatile long telemetryInterval = TELEMETRY_INTERVAL;
    private volatile long heartbeatInterval = HEARTBEAT_INTERVAL;
    private volatile double minimumTemperature = 20.0;
    private volatile double maximumTemperature = 80.0;
    private volatile double simulatedBatteryLevel = 80.0;
    private volatile double simulatedSignalStrength = 75.0;
    private volatile String telemetryMode = "MANUAL";

    public SatelliteConfig(String satelliteId) {
        this.satelliteId = satelliteId;
        this.groundStationHost = System.getProperty("satellite.ground.station.host", "");
        this.tcpPort = Integer.getInteger("satellite.tcp.port", TCP_PORT);
        this.udpPort = Integer.getInteger("satellite.udp.port", UDP_PORT);
    }

    public SatelliteConfig(SatelliteDeviceConfiguration deviceConfiguration) {
        this(deviceConfiguration.satelliteId(), deviceConfiguration.groundStationIp(),
                deviceConfiguration.tcpPort(), deviceConfiguration.udpPort());
    }

    public SatelliteConfig(String satelliteId, String groundStationHost, int tcpPort, int udpPort) {
        if (satelliteId == null || satelliteId.isBlank()) throw new IllegalArgumentException("Satellite ID is required");
        if (groundStationHost == null || groundStationHost.isBlank()) throw new IllegalArgumentException("Ground Station host is required");
        if (tcpPort < 1 || tcpPort > 65535 || udpPort < 1 || udpPort > 65535) throw new IllegalArgumentException("Satellite ports must be between 1 and 65535");
        this.satelliteId = satelliteId;
        this.groundStationHost = groundStationHost;
        this.tcpPort = tcpPort;
        this.udpPort = udpPort;
    }

    public String getSatelliteId() {
        return satelliteId;
    }
    public int getTcpPort() { return tcpPort; }
    public int getUdpPort() { return udpPort; }
    public String getGroundStationHost() { return groundStationHost; }
    public long getTelemetryInterval() { return telemetryInterval; }
    public long getHeartbeatInterval() { return heartbeatInterval; }
    public double getMinimumTemperature() { return minimumTemperature; }
    public double getMaximumTemperature() { return maximumTemperature; }
    public double getSimulatedBatteryLevel() { return simulatedBatteryLevel; }
    public double getSimulatedSignalStrength() { return simulatedSignalStrength; }
    public String getTelemetryMode() { return telemetryMode; }
    public synchronized void apply(long telemetry, long heartbeat, double minimum, double maximum, double battery, double signal) {
        apply(telemetry, heartbeat, minimum, maximum, battery, signal, telemetryMode);
    }
    public synchronized void apply(long telemetry, long heartbeat, double minimum, double maximum,
            double battery, double signal, String mode) {
        if (telemetry < 100 || telemetry > 60000 || heartbeat < 250 || heartbeat > 60000
                || !Double.isFinite(minimum) || !Double.isFinite(maximum) || minimum < -100 || maximum > 150
                || minimum >= maximum || !Double.isFinite(battery) || battery < 0 || battery > 100
                || !Double.isFinite(signal) || signal < 0 || signal > 100
                || mode == null || !("MANUAL".equalsIgnoreCase(mode) || "SIMULATION".equalsIgnoreCase(mode)))
            throw new IllegalArgumentException("Invalid satellite configuration");
        telemetryInterval = telemetry; heartbeatInterval = heartbeat; minimumTemperature = minimum;
        maximumTemperature = maximum; simulatedBatteryLevel = battery; simulatedSignalStrength = signal;
        telemetryMode = mode.toUpperCase(java.util.Locale.ROOT);
    }
    public synchronized void reset() {
        String currentMode = telemetryMode;
        telemetryInterval = TELEMETRY_INTERVAL;
        heartbeatInterval = HEARTBEAT_INTERVAL;
        minimumTemperature = 20.0;
        maximumTemperature = 80.0;
        simulatedBatteryLevel = 80.0;
        simulatedSignalStrength = 75.0;
        telemetryMode = currentMode;
    }
}
