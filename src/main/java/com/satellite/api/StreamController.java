package com.satellite.api;

import com.satellite.server.SatelliteStateService;
import java.io.IOException;
import java.util.function.Consumer;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import jakarta.annotation.PreDestroy;

@RestController
@RequestMapping("/api/v1")
public class StreamController {
    private final CopyOnWriteArrayList<SseEmitter> clients = new CopyOnWriteArrayList<>();
    private final AtomicLong ids = new AtomicLong();
    private final SatelliteStateService state;
    private final Consumer<SatelliteStateService.StationEvent> broadcaster;
    private final ScheduledExecutorService keepAlive = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "SSE-Keep-Alive");
        thread.setDaemon(true);
        return thread;
    });
    public StreamController(SatelliteStateService state) {
        this.state = state;
        this.broadcaster = event -> {
            for (SseEmitter client : clients) {
                try { client.send(SseEmitter.event().id(Long.toString(ids.incrementAndGet())).name(event.type()).data(event, MediaType.APPLICATION_JSON)); }
                catch (IOException | IllegalStateException e) { clients.remove(client); client.complete(); }
            }
        };
        state.addListener(broadcaster);
        keepAlive.scheduleAtFixedRate(this::sendKeepAlive, 10, 10, TimeUnit.SECONDS);
    }
    private void sendKeepAlive() {
        for (SseEmitter client : clients) {
            try { client.send(SseEmitter.event().comment("keep-alive")); }
            catch (IOException | IllegalStateException e) {
                clients.remove(client);
                client.complete();
            }
        }
    }
    @PreDestroy public void close() {
        keepAlive.shutdownNow();
        state.removeListener(broadcaster);
        clients.forEach(SseEmitter::complete);
        clients.clear();
    }
    @GetMapping(value="/stream", produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream() {
        SseEmitter emitter = new SseEmitter(0L); clients.add(emitter);
        emitter.onCompletion(() -> clients.remove(emitter)); emitter.onTimeout(() -> clients.remove(emitter));
        emitter.onError(error -> clients.remove(emitter));
        try { emitter.send(SseEmitter.event().name("connected").data("{}")); }
        catch (IOException e) { clients.remove(emitter); emitter.complete(); }
        return emitter;
    }
}
