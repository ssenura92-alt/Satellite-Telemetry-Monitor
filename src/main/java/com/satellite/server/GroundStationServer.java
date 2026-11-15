
package com.satellite.server;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Scanner;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class GroundStationServer {

    private static final int TCP_PORT = 6000;

    private ServerSocket serverSocket;
    private ExecutorService clientThreadPool;
    private SatelliteManager satelliteManager;
    private CommandHandler commandHandler;
    private SatelliteStateService satelliteStateService;
    private UDPReceiver udpReceiver;
    private Thread udpReceiverThread;
    private Thread acceptThread;
    private volatile int tcpPort = TCP_PORT;
    private final AtomicBoolean shutdownStarted = new AtomicBoolean();

    public void startServer() {
        clientThreadPool = Executors.newCachedThreadPool();
        try {
            satelliteStateService = new SatelliteStateService();
            tcpPort = Integer.getInteger("satellite.tcp.port", satelliteStateService.getConfiguration().tcpPort());
            int udpPort = Integer.getInteger("satellite.udp.port", satelliteStateService.getConfiguration().udpPort());
            var currentConfiguration = satelliteStateService.getConfiguration();
            satelliteStateService.setStationConfiguration(new SatelliteStateService.StationConfiguration(
                    currentConfiguration.stationId(), currentConfiguration.location(), tcpPort, udpPort,
                    currentConfiguration.offlineTimeoutMs(), currentConfiguration.defaultTelemetryIntervalMs(),
                    currentConfiguration.defaultHeartbeatIntervalMs()));
            satelliteManager = new SatelliteManager(satelliteStateService);
            commandHandler = new CommandHandler(satelliteManager, satelliteStateService);
            TelemetryProcessor.setStateService(satelliteStateService);
            SatelliteActivityMonitor.setStateService(satelliteStateService);
            AlertManager.setStateService(satelliteStateService);
            SatelliteManager.setDefaultStateService(satelliteStateService);

            udpReceiver = new UDPReceiver(udpPort);
            udpReceiverThread = new Thread(udpReceiver::run, "UDP-Receiver");
            udpReceiverThread.setDaemon(true);
            udpReceiverThread.start();
            serverSocket = new ServerSocket(tcpPort);
            if (!udpReceiver.awaitReady(5, TimeUnit.SECONDS)) {
                throw new IOException("UDP receiver did not bind to port " + udpPort);
            }
            ApiRuntime.start(satelliteStateService, satelliteManager);
            acceptThread = new Thread(this::acceptConnections, "TCP-Acceptor");
            acceptThread.setDaemon(true);
            acceptThread.start();
            System.out.println("================================");
            System.out.println(" SATELLITE GROUND STATION");
            System.out.println("================================");
            System.out.println("Server started on port: " + tcpPort);
            System.out.println("Waiting for satellite connections...");

            startCommandConsole();
            acceptThread.join();

        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            System.err.println("Ground Station TCP server error: " + e.getMessage());
            if (serverSocket != null && !serverSocket.isClosed()) e.printStackTrace();

        } finally {
            stopServer();
        }
    }

    private void acceptConnections() {
        while (serverSocket != null && !serverSocket.isClosed()) {
            try {
                Socket satelliteSocket = serverSocket.accept();
                System.out.println("New connection received from: " + satelliteSocket.getInetAddress());
                try {
                    clientThreadPool.execute(new SatelliteHandler(
                            satelliteSocket,
                            satelliteManager,
                            satelliteStateService,
                            ApiRuntime.getCommandService()));
                } catch (java.util.concurrent.RejectedExecutionException error) {
                    try { satelliteSocket.close(); } catch (IOException ignored) { }
                }
            } catch (IOException error) {
                if (serverSocket != null && !serverSocket.isClosed()) {
                    System.err.println("Ground Station TCP server error: " + error.getMessage());
                }
                return;
            }
        }
    }

    public boolean sendCommandToSatellite(String satelliteId, String command) {

        return commandHandler.sendCommand(satelliteId, command);
    }

    public SatelliteManager getSatelliteManager() {

        return satelliteManager;
    }

    private void startCommandConsole() {

        Thread commandThread = new Thread(() -> {

            try (Scanner scanner = new Scanner(System.in)) {

                System.out.println("\nCommand Console Ready.");
                System.out.println("Format: SAT-01 RESTART");
                System.out.println("Type EXIT to stop the server.");

                while (!serverSocket.isClosed()) {

                    System.out.print("\nEnter command: ");

                    if (!scanner.hasNextLine()) {
                        break;
                    }

                    String input = scanner.nextLine().trim();

                    if (input.equalsIgnoreCase("EXIT")) {
                        stopServer();
                        break;
                    }

                    String[] parts = input.split("\\s+", 2);

                    if (parts.length != 2) {
                        System.out.println(
                                "Invalid format. Example: SAT-01 RESTART"
                        );
                        continue;
                    }

                    String satelliteId = parts[0];
                    String command = parts[1];

                    sendCommandToSatellite(satelliteId, command);
                }

            } catch (Exception e) {

                System.err.println(
                        "Command console error: " + e.getMessage()
                );
            }

        });

        commandThread.setDaemon(true);
        commandThread.start();
    }

    public void stopServer() {
        if (!shutdownStarted.compareAndSet(false, true)) return;

        try {
            if (serverSocket != null && !serverSocket.isClosed()) {
                serverSocket.close();
            }

        } catch (IOException e) {

            System.err.println(
                    "Error closing server: " + e.getMessage()
            );
        }

        if (acceptThread != null && acceptThread != Thread.currentThread()) {
            try {
                acceptThread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (satelliteManager != null) {
            var commandService = ApiRuntime.getCommandService();
            if (commandService != null) satelliteManager.getConnectedSatelliteIds().forEach(commandService::disconnected);
            satelliteManager.disconnectAll();
        }
        if (clientThreadPool != null) {
            clientThreadPool.shutdownNow();
        }
        if (udpReceiver != null) udpReceiver.stop();
        if (udpReceiverThread != null && udpReceiverThread != Thread.currentThread()) {
            try {
                udpReceiverThread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        SatelliteActivityMonitor.stop();
        ApiRuntime.stop();

        System.out.println("Ground Station Server stopped.");
    }

    public static void main(String[] args) {

        GroundStationServer server = new GroundStationServer();
        Runtime.getRuntime().addShutdownHook(new Thread(server::stopServer, "Ground-Station-Shutdown"));
        server.startServer();
    }
}
