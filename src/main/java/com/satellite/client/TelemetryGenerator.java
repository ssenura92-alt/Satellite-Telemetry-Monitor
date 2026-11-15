
package com.satellite.client;

import java.util.concurrent.ThreadLocalRandom;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

public class TelemetryGenerator {

    private final String satelliteId;
    private final ObjectMapper objectMapper;
    private final SatelliteConfig config;

    public TelemetryGenerator(String satelliteId) {
        this(satelliteId, new SatelliteConfig(satelliteId));
    }

    public TelemetryGenerator(String satelliteId, SatelliteConfig config) {
        this.satelliteId = satelliteId;
        this.config = config;
        this.objectMapper = new ObjectMapper();
    }

    public ObjectNode generateTelemetry() {

        ObjectNode telemetry = objectMapper.createObjectNode();

        telemetry.put("type", "TELEMETRY");
        telemetry.put("satelliteId", satelliteId);
        telemetry.put("temperature", randomDouble(config.getMinimumTemperature(), config.getMaximumTemperature()));
        telemetry.put("battery", config.getSimulatedBatteryLevel());
        telemetry.put("altitude", randomDouble(350.0, 450.0));
        telemetry.put("velocity", randomDouble(5.0, 8.0));
        telemetry.put("signalStrength", config.getSimulatedSignalStrength());

        return telemetry;
    }

    private double randomDouble(double min, double max) {

        double value = ThreadLocalRandom.current()
                .nextDouble(min, max);

        return Math.round(value * 10.0) / 10.0;
    }
}
