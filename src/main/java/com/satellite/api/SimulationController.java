package com.satellite.api;

import com.satellite.server.SatelliteSimulationSupervisor;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/simulations")
public class SimulationController {
    private final SatelliteSimulationSupervisor simulations;

    public SimulationController(SatelliteSimulationSupervisor simulations) {
        this.simulations = simulations;
    }

    @PostMapping("/{satelliteId}")
    public Map<String, Object> start(@PathVariable String satelliteId) {
        String id = validateId(satelliteId);
        try {
            simulations.startSatellite(id);
            return Map.of("satelliteId", id, "running", simulations.isRunning(id));
        } catch (IllegalStateException error) {
            throw new ApiException(409, "SIMULATION_START_FAILED", error.getMessage());
        }
    }

    @DeleteMapping("/{satelliteId}")
    public Map<String, Object> stop(@PathVariable String satelliteId) {
        String id = validateId(satelliteId);
        if (!simulations.isRunning(id))
            throw new ApiException(409, "SIMULATED_CLIENT_NOT_RUNNING", "No Ground Station managed simulation is running for " + id);
        simulations.stopSatellite(id);
        return Map.of("satelliteId", id, "running", false);
    }

    private static String validateId(String satelliteId) {
        if (!SatelliteSimulationSupervisor.SATELLITE_IDS.contains(satelliteId))
            throw new ApiException(400, "VALIDATION_ERROR", "Satellite ID must be SAT-01, SAT-02 or SAT-03");
        return satelliteId;
    }
}
