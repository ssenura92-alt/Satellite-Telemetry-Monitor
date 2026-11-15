
package com.satellite.client;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

public class CommandListener implements Runnable {

    private final Socket socket;
    private final String satelliteId;
    private final OutputStream output;
    private final BufferedReader reader;
    private final ObjectMapper objectMapper;
    private final SatelliteClient satelliteClient;

    public CommandListener(Socket socket, SatelliteClient satelliteClient)
            throws IOException {

        this.socket = socket;
        this.satelliteClient = satelliteClient;
        this.satelliteId = satelliteClient.getSatelliteId();

        this.output = socket.getOutputStream();

        this.reader = new BufferedReader(
                new java.io.InputStreamReader(
                        socket.getInputStream(),
                        StandardCharsets.UTF_8
                )
        );

        this.objectMapper = new ObjectMapper();
    }

    @Override
    public void run() {
        try {
            String message;

            while (!socket.isClosed()
                    && (message = reader.readLine()) != null) {

                JsonNode commandMessage;
                try {
                    commandMessage = objectMapper.readTree(message);
                } catch (IOException | RuntimeException error) {
                    System.err.println(satelliteId + " ignored malformed TCP message: " + failureReason(error));
                    continue;
                }

                String messageType =
                        commandMessage.path("type").asText();

                if ("COMMAND".equals(messageType)) {

                    String targetSatellite =
                            commandMessage.path("satelliteId").asText();

                    if (!satelliteId.equals(targetSatellite)) {
                        continue;
                    }

                    String command =
                            commandMessage.path("command").asText();

                    System.out.println(
                            satelliteId + " received command: " + command
                    );

                    CommandOutcome outcome;
                    try {
                        outcome = processCommand(command);
                    } catch (RuntimeException error) {
                        String reason = failureReason(error);
                        System.err.println(satelliteId + " command failed: " + reason);
                        outcome = new CommandOutcome("FAILED", reason);
                    }
                    sendAcknowledgement(outcome.status(), commandMessage.path("commandId").asText(null), outcome.error());
                } else if ("CONFIG_UPDATE".equals(messageType)) {
                    String targetSatellite = commandMessage.path("satelliteId").asText();
                    String commandId = commandMessage.path("commandId").asText();
                    if (!satelliteId.equals(targetSatellite)) continue;
                    JsonNode config = commandMessage.path("config");
                    String status = "FAILED";
                    String error = null;
                    try {
                        if (config.hasNonNull("telemetryMode")) {
                            satelliteClient.applyConfiguration(config.path("telemetryIntervalMs").asLong(),
                                    config.path("heartbeatIntervalMs").asLong(), config.path("minimumTemperature").asDouble(),
                                    config.path("maximumTemperature").asDouble(), config.path("simulatedBatteryLevel").asDouble(),
                                    config.path("simulatedSignalStrength").asDouble(), config.path("telemetryMode").asText());
                        } else {
                            satelliteClient.applyConfiguration(config.path("telemetryIntervalMs").asLong(),
                                    config.path("heartbeatIntervalMs").asLong(), config.path("minimumTemperature").asDouble(),
                                    config.path("maximumTemperature").asDouble(), config.path("simulatedBatteryLevel").asDouble(),
                                    config.path("simulatedSignalStrength").asDouble());
                        }
                        status = "SUCCESS";
                    } catch (RuntimeException e) {
                        error = failureReason(e);
                        System.err.println("Configuration rejected: " + error);
                    }
                    sendAcknowledgement(status, commandId, error);
                } else if ("MANUAL_TELEMETRY".equals(messageType)) {
                    String targetSatellite = commandMessage.path("satelliteId").asText();
                    String commandId = commandMessage.path("commandId").asText();
                    if (!satelliteId.equals(targetSatellite)) continue;
                    String status = "FAILED";
                    String error = null;
                    try {
                        satelliteClient.submitManualTelemetry(commandMessage.path("telemetry"));
                        status = "SUCCESS";
                    } catch (IOException | RuntimeException e) {
                        error = failureReason(e);
                        System.err.println("Manual telemetry rejected: " + error);
                    }
                    sendAcknowledgement(status, commandId, error);
                }
            }

        } catch (IOException e) {
            if (!socket.isClosed()) {
                System.err.println(
                        satelliteId + " command listener error: "
                                + e.getMessage()
                );
            }
        } finally {
            satelliteClient.commandConnectionClosed();
        }
    }

    private CommandOutcome processCommand(String command) {

        switch (command.toUpperCase(java.util.Locale.ROOT)) {

            case "RESTART":
                satelliteClient.restartSimulation();
                System.out.println(
                        satelliteId + " restarting simulation."
                );
                return new CommandOutcome("SUCCESS", null);

            case "STATUS":
                System.out.println(
                        satelliteId + " status requested."
                );
                return new CommandOutcome("SUCCESS", null);

            case "PAUSE":
                satelliteClient.pauseTelemetry();
                System.out.println(
                        satelliteId + " telemetry paused."
                );
                return new CommandOutcome("SUCCESS", null);

            case "RESUME":
                satelliteClient.resumeTelemetry();
                System.out.println(
                        satelliteId + " telemetry resumed."
                );
                return new CommandOutcome("SUCCESS", null);

            default:
                System.out.println("Unknown command: " + command);
                return new CommandOutcome("FAILED", "Unsupported command: " + command);
        }
    }

    private void sendAcknowledgement(String status, String commandId) {
        sendAcknowledgement(status, commandId, null);
    }

    private void sendAcknowledgement(String status, String commandId, String error) throws IOException {
        ObjectNode acknowledgement = objectMapper.createObjectNode();
        acknowledgement.put("type", "ACK");
        acknowledgement.put("satelliteId", satelliteId);
        acknowledgement.put("status", status);
        if (commandId != null && !commandId.isBlank()) acknowledgement.put("commandId", commandId);
        if (error != null && !error.isBlank()) acknowledgement.put("error", error);

        byte[] message = objectMapper.writeValueAsString(acknowledgement).getBytes(StandardCharsets.UTF_8);
        synchronized (socket) {
            output.write(message);
            output.write(System.lineSeparator().getBytes(StandardCharsets.UTF_8));
            output.flush();
        }
        System.out.println(satelliteId + " sent ACK: " + status);
    }

    private record CommandOutcome(String status, String error) { }

    private static String failureReason(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }
}
