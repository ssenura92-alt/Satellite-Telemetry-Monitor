import assert from "node:assert/strict";
import test from "node:test";
import {
  isAssignedSatelliteEvent,
  loadSatelliteIdentity,
  resetSatelliteIdentity,
  saveSatelliteIdentity,
} from "../src/deviceConfig.ts";

class MemoryStorage {
  values = new Map();

  getItem(key) {
    return this.values.get(key) ?? null;
  }

  setItem(key, value) {
    this.values.set(key, value);
  }

  removeItem(key) {
    this.values.delete(key);
  }
}

test("satellite identity persists per browser storage and can be reset", () => {
  const storage = new MemoryStorage();
  assert.equal(loadSatelliteIdentity(storage), null);
  saveSatelliteIdentity("SAT-02", storage);
  assert.equal(loadSatelliteIdentity(storage), "SAT-02");
  resetSatelliteIdentity(storage);
  assert.equal(loadSatelliteIdentity(storage), null);
});

test("separate browser storage keeps independent satellite assignments", () => {
  const laptopTwoBrowser = new MemoryStorage();
  const laptopThreeBrowser = new MemoryStorage();
  saveSatelliteIdentity("SAT-01", laptopTwoBrowser);
  saveSatelliteIdentity("SAT-02", laptopThreeBrowser);
  assert.equal(loadSatelliteIdentity(laptopTwoBrowser), "SAT-01");
  assert.equal(loadSatelliteIdentity(laptopThreeBrowser), "SAT-02");
});

test("satellite dashboard event filter accepts only the assigned identity", () => {
  assert.equal(isAssignedSatelliteEvent("SAT-01", { satelliteId: "SAT-01" }), true);
  assert.equal(isAssignedSatelliteEvent("SAT-01", { satelliteId: "SAT-02" }), false);
  assert.equal(isAssignedSatelliteEvent("SAT-01", { satelliteId: null }), false);
});
