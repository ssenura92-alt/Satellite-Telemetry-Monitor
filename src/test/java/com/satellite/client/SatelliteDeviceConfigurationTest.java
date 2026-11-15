package com.satellite.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SatelliteDeviceConfigurationTest {
    @TempDir Path temporaryDirectory;

    @Test
    void loadsAllDemonstrationSatelliteIdentitiesAndNetworkSettings() throws Exception {
        for (String satelliteId : new String[] {"SAT-01", "SAT-02", "SAT-03"}) {
            Path path = temporaryDirectory.resolve(satelliteId + ".json");
            Files.writeString(path, """
                    {"satelliteId":"%s","groundStationIp":"192.168.1.10","tcpPort":6000,"udpPort":5001,"apiAddress":"http://192.168.1.10:8080"}
                    """.formatted(satelliteId));

            var configuration = SatelliteDeviceConfiguration.load(path, satelliteId);

            assertEquals(satelliteId, configuration.satelliteId());
            assertEquals("192.168.1.10", configuration.groundStationIp());
            assertEquals(6000, configuration.tcpPort());
            assertEquals(5001, configuration.udpPort());
            assertEquals("http://192.168.1.10:8080", configuration.apiAddress());
            var clientConfiguration = new SatelliteConfig(configuration);
            assertEquals(satelliteId, clientConfiguration.getSatelliteId());
            assertEquals("192.168.1.10", clientConfiguration.getGroundStationHost());
        }
    }

    @Test
    void rejectsClientIdentityThatDiffersFromSavedDeviceIdentity() throws Exception {
        Path path = temporaryDirectory.resolve("device-config.json");
        Files.writeString(path, """
                {"satelliteId":"SAT-01","groundStationIp":"192.168.1.10","tcpPort":6000,"udpPort":5001,"apiAddress":"http://192.168.1.10:8080"}
                """);

        assertThrows(IllegalArgumentException.class, () -> SatelliteDeviceConfiguration.load(path, "SAT-02"));
    }

    @Test
    void rejectsLoopbackAndNonMatchingApiAddresses() {
        assertThrows(IllegalArgumentException.class, () -> new SatelliteDeviceConfiguration(
                "SAT-01", "127.0.0.1", 6000, 5001, "http://127.0.0.1:8080").validate());
        assertThrows(IllegalArgumentException.class, () -> new SatelliteDeviceConfiguration(
                "SAT-01", "192.168.1.10", 6000, 5001, "http://192.168.1.11:8080").validate());
    }

    @Test
    void rejectsUnsupportedIdentityAndInvalidPorts() {
        assertThrows(IllegalArgumentException.class, () -> new SatelliteDeviceConfiguration(
                "SAT-04", "192.168.1.10", 6000, 5001, "http://192.168.1.10:8080").validate());
        assertThrows(IllegalArgumentException.class, () -> new SatelliteDeviceConfiguration(
                "SAT-01", "192.168.1.10", 70000, 5001, "http://192.168.1.10:8080").validate());
    }
}
