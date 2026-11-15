package com.satellite.api;

import com.satellite.server.SatelliteManager;
import com.satellite.server.SatelliteStateService;
import com.satellite.server.ApiRuntime;
import com.satellite.server.SatelliteSimulationSupervisor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class ApiConfiguration {
    @Bean public SatelliteStateService satelliteStateService() { return ApiRuntime.getOrCreateStateService(); }
    @Bean public SatelliteManager satelliteManager(SatelliteStateService state) {
        return ApiRuntime.getManagerOrCreate(state);
    }
    @Bean(destroyMethod = "close") public CommandService commandService(SatelliteManager manager, SatelliteStateService state) { return new CommandService(manager, state); }
    @Bean(destroyMethod = "close") public SatelliteSimulationSupervisor satelliteSimulationSupervisor(
            SatelliteManager manager, SatelliteStateService state) {
        var station = state.getConfiguration();
        return new SatelliteSimulationSupervisor("127.0.0.1", station.tcpPort(), station.udpPort(), manager);
    }
    @Bean public WebMvcConfigurer apiCorsConfigurer(
            @Value("${app.cors.allowed-origins:http://localhost:8443,http://127.0.0.1:8443,http://localhost:5173,http://127.0.0.1:5173}") String allowedOrigins) {
        String[] origins = java.util.Arrays.stream(allowedOrigins.split(",")).map(String::trim).toArray(String[]::new);
        return new WebMvcConfigurer() {
            @Override
public void addCorsMappings(CorsRegistry registry) {
            registry.addMapping("/api/**").allowedOrigins(origins)
            .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
            .allowedHeaders("Content-Type", "Cache-Control", "Last-Event-ID")
            .maxAge(3600);
}
        };
    }
}
