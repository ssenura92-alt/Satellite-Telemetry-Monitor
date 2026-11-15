
package com.satellite.server;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

public class SatelliteHandler implements Runnable {

    private final Socket satelliteSocket;
    private final SatelliteManager satelliteManager;
    private final ObjectMapper objectMapper;
    private final SatelliteStateService stateService;
    private final com.satellite.api.CommandService commandService;

    private String satelliteId;

    public SatelliteHandler(Socket satelliteSocket,
                            SatelliteManager satelliteManager) {
        this(satelliteSocket, satelliteManager, SatelliteManager.getDefaultStateService(), null);
    }

    public SatelliteHandler(Socket satelliteSocket, SatelliteManager satelliteManager,
                            SatelliteStateService stateService) {
        this(satelliteSocket, satelliteManager, stateService, null);
    }

    public SatelliteHandler(Socket satelliteSocket, SatelliteManager satelliteManager,
                            SatelliteStateService stateService, com.satellite.api.CommandService commandService) {

        this.satelliteSocket = satelliteSocket;
        this.satelliteManager = satelliteManager;
        this.objectMapper = new ObjectMapper();
        this.stateService = stateService;
        this.commandService = commandService;
    }

    @Override
    public void run() {

        boolean registered = false;
        String disconnectReason = "Satellite TCP peer closed the connection";

        try (
            BufferedReader reader = new BufferedReader(
                new InputStreamReader(
                    satelliteSocket.getInputStream(),
                    StandardCharsets.UTF_8
                )
            )
        ) {

            String registrationMessage = reader.readLine();

            if (registrationMessage == null) {
                return;
            }

            JsonNode registration =
                    objectMapper.readTree(registrationMessage);

            String messageType = registration.path("type").asText();

            satelliteId = registration.path("satelliteId").asText();

            if (!"REGISTER".equals(messageType) || !satelliteId.matches("SAT-\\d{2}")) {

                System.out.println("Invalid satellite registration.");
                return;
            }

            if (!satelliteManager.registerSatellite(
                    satelliteId, satelliteSocket)) {

                System.out.println(
                        "Registration rejected: " + satelliteId
                );
                return;
            }

            registered = true;

            System.out.println("Satellite registered: " + satelliteId);
            if (commandService != null) {
                var stationConfiguration = stateService.getConfiguration();
                var defaultConfiguration = SatelliteStateService.SatelliteConfiguration.defaults();
                var existingConfiguration = stateService.getSatelliteConfiguration(satelliteId);
                var stationDefaults = new SatelliteStateService.SatelliteConfiguration(
                        stationConfiguration.defaultTelemetryIntervalMs(), stationConfiguration.defaultHeartbeatIntervalMs(),
                        defaultConfiguration.minimumTemperature(), defaultConfiguration.maximumTemperature(),
                        defaultConfiguration.simulatedBatteryLevel(), defaultConfiguration.simulatedSignalStrength());
                var requestedConfiguration = defaultConfiguration.equals(existingConfiguration)
                        ? stationDefaults : existingConfiguration;
                if (!requestedConfiguration.equals(defaultConfiguration)
                        || !requestedConfiguration.equals(existingConfiguration)) {
                    try { commandService.updateConfig(satelliteId, requestedConfiguration); }
                    catch (com.satellite.api.ApiException e) { System.err.println("Could not send station defaults to " + satelliteId + ": " + e.getMessage()); }
                }
            }

            String message;

            while ((message = reader.readLine()) != null) {

                JsonNode receivedMessage =
                        objectMapper.readTree(message);

                String receivedType =
                        receivedMessage.path("type").asText();

                if ("ACK".equals(receivedType)) {

                    String acknowledgedSatellite =
                            receivedMessage.path("satelliteId").asText();

                    String status =
                            receivedMessage.path("status").asText();
                    String commandError = receivedMessage.path("error").asText(null);

                    if (!satelliteId.equals(acknowledgedSatellite)) {

                        System.out.println(
                                "Invalid ACK: Satellite ID mismatch."
                        );

                    } else if ("SUCCESS".equalsIgnoreCase(status)) {

                        if (commandService != null) {
                            String commandId = receivedMessage.path("commandId").asText(null);
                            if (commandId == null) commandService.legacyAcknowledged(satelliteId, status, commandError);
                            else commandService.acknowledged(commandId, satelliteId, status, commandError);
                        }

                        System.out.println(
                                "Command acknowledged by " + satelliteId
                        );

                        System.out.println(
                                "Command execution status: SUCCESS"
                        );

                    } else {

                        if (commandService != null) {
                            String commandId = receivedMessage.path("commandId").asText(null);
                            if (commandId == null) commandService.legacyAcknowledged(satelliteId, status, commandError);
                            else commandService.acknowledged(commandId, satelliteId, status, commandError);
                        }

                        System.out.println(
                                "Command failed on " + satelliteId
                        );

                        System.out.println(
                                "Command execution status: " + status
                        );
                    }

                } else {

                    System.out.println(
                            satelliteId + " sent: " + message
                    );
                }
            }

        } catch (IOException e) {
            disconnectReason = "Satellite TCP session failed: " + failureReason(e);
            System.out.println(
                    "Satellite connection error: " + e.getMessage()
            );

        } finally {

            if (registered) {

                boolean removed = satelliteManager.removeSatellite(satelliteId, satelliteSocket);
                if (removed && commandService != null)
                    commandService.disconnected(satelliteId, satelliteSocket, disconnectReason);

                System.out.println(
                        "Satellite disconnected: " + satelliteId
                );
            }

            try {

                satelliteSocket.close();

            } catch (IOException e) {

                System.out.println(
                        "Error closing satellite connection."
                );
            }
        }
    }

    private static String failureReason(IOException error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName()
                : error.getClass().getSimpleName() + ": " + message;
    }
}
