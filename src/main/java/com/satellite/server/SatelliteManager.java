package com.satellite.server;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class SatelliteManager {

    private final Map<String, Socket> connectedSatellites = new ConcurrentHashMap<>();
    private final Map<String, Object> connectionLocks = new ConcurrentHashMap<>();
    private static volatile SatelliteStateService defaultStateService = new SatelliteStateService();
    private volatile SatelliteStateService stateService = defaultStateService;

    public SatelliteManager() {
        this.stateService = defaultStateService;
        SatelliteActivityMonitor.setStateService(this.stateService);
    }

    public SatelliteManager(SatelliteStateService stateService) {
        this.stateService = stateService;
        defaultStateService = stateService;
        SatelliteActivityMonitor.setStateService(stateService);
    }

    public void setStateService(SatelliteStateService stateService) {
        this.stateService = stateService;
        defaultStateService = stateService;
        SatelliteActivityMonitor.setStateService(stateService);
    }

    public static void setDefaultStateService(SatelliteStateService stateService) { defaultStateService = stateService; }
    public static SatelliteStateService getDefaultStateService() { return defaultStateService; }

    public boolean registerSatellite(String satelliteId, Socket socket) {
        if (satelliteId == null || !satelliteId.matches("SAT-\\d{2}") || !isLocallyUsable(socket)) return false;
        synchronized (connectionLock(satelliteId)) {
            Socket existing = connectedSatellites.get(satelliteId);
            if (existing != null) {
                if (isLocallyUsable(existing)) return false;
                if (connectedSatellites.remove(satelliteId, existing)) stateService.disconnected(satelliteId);
                closeQuietly(existing);
            }
            connectedSatellites.put(satelliteId, socket);
            stateService.register(satelliteId, socket.getInetAddress().getHostAddress() + ":" + socket.getPort());
            return true;
        }
    }

    public void removeSatellite(String satelliteId) {
        Socket socket = connectedSatellites.get(satelliteId);
        if (socket != null) removeSatellite(satelliteId, socket);
    }

    public boolean removeSatellite(String satelliteId, Socket expectedSocket) {
        if (satelliteId == null || expectedSocket == null) return false;
        synchronized (connectionLock(satelliteId)) {
            return removeSatelliteLocked(satelliteId, expectedSocket);
        }
    }

    private boolean removeSatelliteLocked(String satelliteId, Socket expectedSocket) {
        if (!connectedSatellites.remove(satelliteId, expectedSocket)) return false;
        stateService.disconnected(satelliteId);
        return true;
    }

    public TcpWriteResult writeMessage(String satelliteId, Socket expectedSocket, byte[] message) {
        if (satelliteId == null || message == null) {
            return new TcpWriteResult(false, expectedSocket, false, "Invalid TCP delivery request");
        }
        synchronized (connectionLock(satelliteId)) {
            Socket activeSocket = connectedSatellites.get(satelliteId);
            if (activeSocket != expectedSocket || activeSocket == null) {
                if (activeSocket == null && expectedSocket == null) stateService.disconnected(satelliteId);
                String detail = activeSocket == null
                        ? "No active TCP session is registered for " + satelliteId
                        : "TCP session for " + satelliteId + " changed before delivery";
                return new TcpWriteResult(false, expectedSocket, expectedSocket != null, detail);
            }
            if (!isLocallyUsable(activeSocket)) {
                boolean removed = removeSatelliteLocked(satelliteId, activeSocket);
                closeQuietly(activeSocket);
                return new TcpWriteResult(false, activeSocket, removed,
                        "TCP session for " + satelliteId + " is closed or shut down");
            }
            try {
                OutputStream output = activeSocket.getOutputStream();
                output.write(message);
                output.write(System.lineSeparator().getBytes(StandardCharsets.UTF_8));
                output.flush();
                return new TcpWriteResult(true, activeSocket, false, null);
            } catch (IOException error) {
                boolean removed = removeSatelliteLocked(satelliteId, activeSocket);
                closeQuietly(activeSocket);
                return new TcpWriteResult(false, activeSocket, removed,
                        "TCP write failed for " + satelliteId + ": " + failureReason(error));
            }
        }
    }

    public void disconnectAll() {
        connectedSatellites.forEach((id, socket) -> {
            if (removeSatellite(id, socket)) closeQuietly(socket);
        });
    }

    public Socket getSatellite(String satelliteId) {
        return connectedSatellites.get(satelliteId);
    }

    public Set<String> getConnectedSatelliteIds() {
        return Set.copyOf(connectedSatellites.keySet());
    }

    public int getConnectedSatelliteCount() {
        return connectedSatellites.size();
    }

    public boolean isConnected(String satelliteId) {
        return isLocallyUsable(connectedSatellites.get(satelliteId));
    }

    public boolean isRegistered(String satelliteId) {
        SatelliteStateService.SatelliteView registered = stateService.getSatellite(satelliteId);
        return isConnected(satelliteId) && registered != null && registered.connected();
    }

    public SatelliteStateService getStateService() { return stateService; }

    private Object connectionLock(String satelliteId) {
        return connectionLocks.computeIfAbsent(satelliteId, ignored -> new Object());
    }

    private static boolean isLocallyUsable(Socket socket) {
        return socket != null && socket.isConnected() && !socket.isClosed()
                && !socket.isInputShutdown() && !socket.isOutputShutdown();
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) return;
        try { socket.close(); } catch (IOException ignored) { }
    }

    private static String failureReason(IOException error) {
        String message = error.getMessage();
        String detail = message == null || message.isBlank() ? error.getClass().getSimpleName()
                : error.getClass().getSimpleName() + ": " + message;
        Throwable cause = error.getCause();
        if (cause != null && cause.getMessage() != null && !cause.getMessage().isBlank())
            detail += " (" + cause.getClass().getSimpleName() + ": " + cause.getMessage() + ")";
        return detail;
    }

    public record TcpWriteResult(boolean delivered, Socket connection, boolean connectionLost, String error) { }
}
