package com.satellite.server;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class UDPReceiver {

    private final int port;
    private final CountDownLatch startupCompleted = new CountDownLatch(1);
    private volatile DatagramSocket activeSocket;
    private volatile boolean running = true;
    private volatile boolean startupFailed;

    public UDPReceiver() { this(Integer.getInteger("satellite.udp.port", 5001)); }
    public UDPReceiver(int port) { this.port = port; }

    public static void main(String[] args) {
        new UDPReceiver().run();
    }

    public void run() {
        try (DatagramSocket socket = new DatagramSocket(port)) {
            activeSocket = socket;
            startupCompleted.countDown();

            System.out.println("Ground Station UDP Receiver Started!");
            System.out.println("Listening on port: " + socket.getLocalPort());
            SatelliteActivityMonitor.start();

            while (running) {

                byte[] buffer = new byte[2048];

                DatagramPacket packet = new DatagramPacket(
                        buffer,
                        buffer.length
                );

                socket.receive(packet);

                String message = new String(
                        packet.getData(),
                        packet.getOffset(),
                        packet.getLength(),
                        StandardCharsets.UTF_8
                );

                System.out.println("------------------------");
                System.out.println("Packet received from: "
                        + packet.getAddress().getHostAddress());

                TelemetryProcessor.process(message, packet.getAddress().getHostAddress());
            }

        } catch (Exception e) {
            startupFailed = true;
            startupCompleted.countDown();
            if (running) System.out.println("Error: " + e.getMessage());
        } finally {
            activeSocket = null;
        }
    }

    public void stop() {
        running = false;
        if (activeSocket != null) activeSocket.close();
    }

    public boolean isBound() { return activeSocket != null && activeSocket.isBound(); }
    public int boundPort() { return activeSocket == null ? -1 : activeSocket.getLocalPort(); }

    public boolean awaitReady(long timeout, TimeUnit unit) throws InterruptedException {
        return startupCompleted.await(timeout, unit) && !startupFailed && isBound();
    }
}
