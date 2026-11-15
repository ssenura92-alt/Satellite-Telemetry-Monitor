import assert from "node:assert/strict";
import { once } from "node:events";
import http from "node:http";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { test } from "node:test";
import { createServer } from "vite";

test("Vite forwards same-origin REST and SSE requests to the configured Ground Station API", async () => {
  const upstream = http.createServer((request, response) => {
    if (request.url === "/api/v1/dashboard") {
      response.writeHead(200, { "content-type": "application/json" });
      response.end(JSON.stringify({ stationId: "GS-TEST" }));
      return;
    }
    if (request.url === "/api/v1/stream") {
      response.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache" });
      response.end('event: telemetry\ndata: {"temperature":23.5}\n\n');
      return;
    }
    response.writeHead(404);
    response.end();
  });

  upstream.listen(0, "127.0.0.1");
  await once(upstream, "listening");
  const upstreamAddress = upstream.address();
  const previousTarget = process.env.API_PROXY_TARGET;
  process.env.API_PROXY_TARGET = `http://127.0.0.1:${upstreamAddress.port}`;
  const configFile = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../vite.config.ts");
  const vite = await createServer({
    configFile,
    logLevel: "silent",
    server: { host: "127.0.0.1", port: 0, strictPort: false },
  });

  try {
    await vite.listen();
    const address = vite.httpServer.address();
    assert.ok(address && typeof address !== "string");
    const base = `http://127.0.0.1:${address.port}`;

    const dashboardResponse = await fetch(`${base}/api/v1/dashboard`);
    assert.equal(dashboardResponse.status, 200);
    assert.deepEqual(await dashboardResponse.json(), { stationId: "GS-TEST" });

    const streamResponse = await fetch(`${base}/api/v1/stream`, { headers: { accept: "text/event-stream" } });
    assert.equal(streamResponse.status, 200);
    assert.match(streamResponse.headers.get("content-type") ?? "", /^text\/event-stream/);
    assert.match(await streamResponse.text(), /event: telemetry\ndata: \{"temperature":23\.5\}/);
  } finally {
    await vite.close();
    upstream.close();
    await once(upstream, "close");
    if (previousTarget === undefined) delete process.env.API_PROXY_TARGET;
    else process.env.API_PROXY_TARGET = previousTarget;
  }
});
