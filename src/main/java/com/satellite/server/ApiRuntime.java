package com.satellite.server;

import com.satellite.api.ApiApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.ApplicationContextInitializer;

public final class ApiRuntime {
    private static ConfigurableApplicationContext context;
    private static SatelliteStateService runtimeState;
    private static SatelliteManager runtimeManager;
    private ApiRuntime() { }
    public static synchronized void start(SatelliteStateService state, SatelliteManager manager) {
        if (context != null) return;
        runtimeState = state;
        runtimeManager = manager;
        SatelliteManager.setDefaultStateService(state);
        context = new SpringApplicationBuilder(ApiApplication.class)
                .web(WebApplicationType.SERVLET)
                .properties("server.port=" + Integer.getInteger("API_PORT", 8080), "spring.main.banner-mode=off")
                .initializers((ApplicationContextInitializer<org.springframework.context.ConfigurableApplicationContext>) ctx -> {
                    ctx.getBeanFactory().registerSingleton("satelliteStateService", state);
                    ctx.getBeanFactory().registerSingleton("satelliteManager", manager);
                }).run();
        System.out.println("REST API started on port " + Integer.getInteger("API_PORT", 8080) + ".");
    }
    public static synchronized void stop() {
        if (context != null) { context.close(); context = null; }
    }
    public static synchronized com.satellite.api.CommandService getCommandService() {
        return context == null ? null : context.getBean(com.satellite.api.CommandService.class);
    }
    public static synchronized SatelliteStateService getOrCreateStateService() {
        if (runtimeState == null) runtimeState = new SatelliteStateService();
        return runtimeState;
    }
    public static synchronized SatelliteManager getManagerOrCreate(SatelliteStateService state) {
        if (runtimeManager == null) runtimeManager = new SatelliteManager(state);
        return runtimeManager;
    }
}
