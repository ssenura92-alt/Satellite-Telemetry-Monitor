package com.satellite.server;

import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class SatelliteActivityMonitor {
    private static volatile long timeoutMs = SatelliteStateService.DEFAULT_OFFLINE_TIMEOUT_MS;
    private static volatile SatelliteStateService stateService = SatelliteManager.getDefaultStateService();
    private static ScheduledExecutorService scheduler = newScheduler();
    private static boolean started;

    public static synchronized void setStateService(SatelliteStateService service) {
        stateService = service;
        stateService.setOfflineTimeout(timeoutMs);
    }

    public static void setTimeout(long timeout) {
        timeoutMs = timeout;
        stateService.setOfflineTimeout(timeout);
    }

    public static void checkOfflineNow() {
        checkOffline();
    }

    public static void registered(String satelliteId) { }

    public static void telemetryReceived(String satelliteId) {
        stateService.markOnline(satelliteId, Instant.now());
    }

    public static void heartbeatReceived(String satelliteId) {
        stateService.heartbeat(satelliteId, Instant.now());
    }

    public static synchronized void start() {
        if (started && !scheduler.isShutdown()) return;
        if (scheduler.isShutdown()) scheduler = newScheduler();
        started = true;
        scheduler.scheduleAtFixedRate(SatelliteActivityMonitor::checkOffline, 1, 1, TimeUnit.SECONDS);
        System.out.println("Satellite Offline Monitoring Started!");
    }

    public static synchronized void stop() {
        scheduler.shutdownNow();
        started = false;
    }

    private static ScheduledExecutorService newScheduler() {
        return Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "Satellite-Offline-Monitor");
            thread.setDaemon(true);
            return thread;
        });
    }

    private static void checkOffline() {
        for (SatelliteStateService.LivenessTransition transition : stateService.refreshLiveness(Instant.now())) {
            if ("OFFLINE".equals(transition.status()))
                System.out.println("[OFFLINE] " + transition.satelliteId() + " - No telemetry or heartbeat for " + timeoutMs + " ms");
        }
    }
}
