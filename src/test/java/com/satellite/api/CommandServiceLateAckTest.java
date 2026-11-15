package com.satellite.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.satellite.server.SatelliteManager;
import com.satellite.server.SatelliteStateService;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class CommandServiceLateAckTest {
    @Test void commandWithoutAckMovesOutOfPendingAndLateAckReconcilesItsSingleHistoryRecord() throws Exception {
        var state = new SatelliteStateService();
        var manager = new SatelliteManager(state);
        var mapper = new ObjectMapper();

        try (var listener = new ServerSocket(0);
             var device = new Socket("127.0.0.1", listener.getLocalPort());
             var station = listener.accept()) {
            assertTrue(manager.registerSatellite("SAT-21", station));
            var commands = new CommandService(manager, state, 100);
            try {
                var submitted = commands.send("SAT-21", "STATUS");
                var deviceReader = new BufferedReader(new InputStreamReader(device.getInputStream(), StandardCharsets.UTF_8));
                var request = mapper.readTree(deviceReader.readLine());
                assertEquals(submitted.commandId(), request.path("commandId").asText());

                await(() -> command(state, submitted.commandId()).status().equals("TIMEOUT"), Duration.ofSeconds(2));
                assertEquals("TIMEOUT", command(state, submitted.commandId()).status());

                commands.acknowledged(request.path("commandId").asText(), "SAT-21", "SUCCESS");

                await(() -> command(state, submitted.commandId()).status().equals("ACKNOWLEDGED"), Duration.ofSeconds(2));
                assertEquals(1, state.getCommands("SAT-21").stream()
                        .filter(record -> record.commandId().equals(submitted.commandId())).count());
            } finally {
                commands.close();
            }
        } finally {
            manager.disconnectAll();
        }
    }

    @Test void lateSuccessfulResumeAckReconcilesTimedOutCommandAndPausedState() throws Exception {
        var state = new SatelliteStateService();
        var manager = new SatelliteManager(state);
        var mapper = new ObjectMapper();

        try (var listener = new ServerSocket(0);
             var device = new Socket("127.0.0.1", listener.getLocalPort());
             var station = listener.accept()) {
            assertTrue(manager.registerSatellite("SAT-21", station));
            state.setTelemetryPaused("SAT-21", true);
            var commands = new CommandService(manager, state, 100);
            try {
                var submitted = commands.send("SAT-21", "RESUME");
                var deviceReader = new BufferedReader(new InputStreamReader(device.getInputStream(), StandardCharsets.UTF_8));
                var request = mapper.readTree(deviceReader.readLine());
                assertEquals(submitted.commandId(), request.path("commandId").asText());

                await(() -> command(state, submitted.commandId()).status().equals("TIMEOUT"), Duration.ofSeconds(2));
                assertTrue(state.getSatellite("SAT-21").telemetryPaused());

                commands.acknowledged(request.path("commandId").asText(), "SAT-21", "SUCCESS");

                await(() -> command(state, submitted.commandId()).status().equals("ACKNOWLEDGED"), Duration.ofSeconds(2));
                assertFalse(state.getSatellite("SAT-21").telemetryPaused());
                assertEquals("SUCCESS", command(state, submitted.commandId()).ackStatus());
                assertEquals(1, state.getCommands("SAT-21").stream()
                        .filter(record -> record.commandId().equals(submitted.commandId())).count());
            } finally {
                commands.close();
            }
        } finally {
            manager.disconnectAll();
        }
    }

    private static SatelliteStateService.CommandRecord command(SatelliteStateService state, String commandId) {
        return state.getCommands("SAT-21").stream().filter(record -> record.commandId().equals(commandId))
                .findFirst().orElseThrow();
    }

    private static void await(java.util.function.BooleanSupplier condition, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), "Timed out waiting for late ACK reconciliation");
    }
}
