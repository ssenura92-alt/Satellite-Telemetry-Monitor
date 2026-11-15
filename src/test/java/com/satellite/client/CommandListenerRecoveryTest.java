package com.satellite.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

class CommandListenerRecoveryTest {
    @Test
    @Timeout(10)
    void runtimeCommandFailureReturnsCorrelatedAckAndDoesNotStopTcpReader() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (ServerSocket listener = new ServerSocket(0);
             Socket stationSide = new Socket("127.0.0.1", listener.getLocalPort());
             Socket satelliteSide = listener.accept()) {
            CommandListener commandListener = new CommandListener(satelliteSide, new FailingRestartSatellite());
            Thread listenerThread = new Thread(commandListener, "Command-Listener-Recovery-Test");
            listenerThread.setDaemon(true);
            listenerThread.start();

            PrintWriter commandWriter = new PrintWriter(stationSide.getOutputStream(), true, StandardCharsets.UTF_8);
            BufferedReader acknowledgements = new BufferedReader(new InputStreamReader(
                    stationSide.getInputStream(), StandardCharsets.UTF_8));
            commandWriter.println(command(mapper, "RESTART", "restart-after-pause"));
            JsonNode failed = mapper.readTree(acknowledgements.readLine());
            assertEquals("ACK", failed.path("type").asText());
            assertEquals("restart-after-pause", failed.path("commandId").asText());
            assertEquals("FAILED", failed.path("status").asText());
            assertEquals("Injected restart failure", failed.path("error").asText());

            commandWriter.println(command(mapper, "STATUS", "status-after-failure"));
            JsonNode succeeded = mapper.readTree(acknowledgements.readLine());
            assertEquals("status-after-failure", succeeded.path("commandId").asText());
            assertEquals("SUCCESS", succeeded.path("status").asText());
            assertTrue(listenerThread.isAlive());
        }
    }

    private static String command(ObjectMapper mapper, String command, String commandId) throws Exception {
        return mapper.createObjectNode().put("type", "COMMAND").put("satelliteId", "SAT-01")
                .put("command", command).put("commandId", commandId).toString();
    }

    private static final class FailingRestartSatellite extends SatelliteClient {
        FailingRestartSatellite() { super("SAT-01"); }
        @Override public synchronized void restartSimulation() { throw new IllegalStateException("Injected restart failure"); }
    }
}
