package com.satellite.server;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

public class CommandHandler {

    private final SatelliteManager satelliteManager;
    private final ObjectMapper objectMapper;

    public CommandHandler(SatelliteManager satelliteManager) {
        this(satelliteManager, SatelliteManager.getDefaultStateService());
    }

    public CommandHandler(SatelliteManager satelliteManager, SatelliteStateService stateService) {
        this.satelliteManager = satelliteManager;
        this.objectMapper = new ObjectMapper();
    }

    public boolean sendCommand(String satelliteId, String command) {
        return sendCommand(satelliteId, null, command);
    }

    public boolean sendCommand(String satelliteId, String commandId, String command) {
        return deliverCommand(satelliteId, commandId, command, satelliteManager.getSatellite(satelliteId)).delivered();
    }

    public DeliveryResult deliverCommand(String satelliteId, String commandId, String command, Socket expectedConnection) {
        ObjectNode commandMessage = objectMapper.createObjectNode();
        commandMessage.put("type", "COMMAND");
        commandMessage.put("satelliteId", satelliteId);
        commandMessage.put("command", command);
        if (commandId != null) commandMessage.put("commandId", commandId);
        return deliver(satelliteId, expectedConnection, commandMessage);
    }

    public boolean sendConfigUpdate(String satelliteId, String commandId,
                                    SatelliteStateService.SatelliteConfiguration config) {
        return deliverConfigUpdate(satelliteId, commandId, config,
                satelliteManager.getSatellite(satelliteId)).delivered();
    }

    public DeliveryResult deliverConfigUpdate(String satelliteId, String commandId,
            SatelliteStateService.SatelliteConfiguration config, Socket expectedConnection) {
        ObjectNode message = objectMapper.createObjectNode();
        message.put("type", "CONFIG_UPDATE");
        message.put("satelliteId", satelliteId);
        message.put("commandId", commandId);
        message.set("config", objectMapper.valueToTree(config));
        return deliver(satelliteId, expectedConnection, message);
    }

    public boolean sendManualTelemetry(String satelliteId, String commandId,
                                       SatelliteStateService.TelemetrySample telemetry) {
        return deliverManualTelemetry(satelliteId, commandId, telemetry,
                satelliteManager.getSatellite(satelliteId)).delivered();
    }

    public DeliveryResult deliverManualTelemetry(String satelliteId, String commandId,
            SatelliteStateService.TelemetrySample telemetry, Socket expectedConnection) {
        ObjectNode message = objectMapper.createObjectNode();
        message.put("type", "MANUAL_TELEMETRY");
        message.put("satelliteId", satelliteId);
        message.put("commandId", commandId);
        ObjectNode values = objectMapper.createObjectNode();
        values.put("temperature", telemetry.temperature());
        values.put("battery", telemetry.battery());
        values.put("altitude", telemetry.altitude());
        values.put("velocity", telemetry.velocity());
        values.put("signalStrength", telemetry.signalStrength());
        message.set("telemetry", values);
        return deliver(satelliteId, expectedConnection, message);
    }

    private DeliveryResult deliver(String satelliteId, Socket expectedConnection, ObjectNode message) {
        try {
            byte[] bytes = objectMapper.writeValueAsString(message).getBytes(StandardCharsets.UTF_8);
            SatelliteManager.TcpWriteResult result = satelliteManager.writeMessage(satelliteId, expectedConnection, bytes);
            if (result.delivered()) {
                System.out.println("TCP message delivered to " + satelliteId + ": " + message.path("type").asText());
            } else {
                System.err.println("TCP delivery to " + satelliteId + " failed: " + result.error());
            }
            return new DeliveryResult(result.delivered(), result.connection(), result.connectionLost(), result.error());
        } catch (IOException | RuntimeException error) {
            String messageText = error.getMessage();
            String reason = messageText == null || messageText.isBlank()
                    ? error.getClass().getSimpleName()
                    : error.getClass().getSimpleName() + ": " + messageText;
            return new DeliveryResult(false, expectedConnection, false,
                    "Could not serialize TCP message for " + satelliteId + ": " + reason);
        }
    }

    public record DeliveryResult(boolean delivered, Socket connection, boolean connectionLost, String error) { }
}
