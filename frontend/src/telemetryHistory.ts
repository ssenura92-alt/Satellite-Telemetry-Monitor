import type { EventRecord, TelemetrySample } from "./api";

export type TelemetryField = "temperature" | "battery" | "altitude" | "velocity" | "signalStrength";

export function mergeTelemetrySamples(
  current: TelemetrySample[],
  incoming: TelemetrySample[],
  satelliteId: string,
  limit = 1000,
): TelemetrySample[] {
  const samples = new Map<string, TelemetrySample>();
  for (const sample of [...current, ...incoming]) {
    if (sample.satelliteId !== satelliteId || !Number.isFinite(Date.parse(sample.timestamp))) continue;
    if (![sample.temperature, sample.battery, sample.altitude, sample.velocity, sample.signalStrength].every(Number.isFinite)) continue;
    samples.set(`${sample.satelliteId}\0${sample.timestamp}`, sample);
  }
  return [...samples.values()]
    .sort((left, right) => Date.parse(left.timestamp) - Date.parse(right.timestamp))
    .slice(-Math.max(1, limit));
}

export function telemetrySampleFromEvent(event: EventRecord, satelliteId: string): TelemetrySample | null {
  if (event.type !== "telemetry" || event.satelliteId !== satelliteId || !event.data || typeof event.data !== "object") return null;
  const sample = event.data as Partial<TelemetrySample>;
  if (sample.satelliteId !== satelliteId || typeof sample.timestamp !== "string") return null;
  if (![sample.temperature, sample.battery, sample.altitude, sample.velocity, sample.signalStrength].every(Number.isFinite)) return null;
  return sample as TelemetrySample;
}

export function selectTelemetrySamples(
  samples: TelemetrySample[],
  satelliteId: string,
  rangeMs: number,
  now = Date.now(),
): TelemetrySample[] {
  const cutoff = now - rangeMs;
  return samples.filter((sample) => {
    const timestamp = Date.parse(sample.timestamp);
    return sample.satelliteId === satelliteId && timestamp >= cutoff && timestamp <= now;
  });
}

export function telemetryValues(samples: TelemetrySample[], field: TelemetryField): number[] {
  return samples.map((sample) => sample[field]).filter(Number.isFinite);
}
