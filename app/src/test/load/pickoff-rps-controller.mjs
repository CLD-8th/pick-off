import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { createInterface } from "node:readline";
import { apiKeys, maxSupportedRps, validateApiWeights } from "./pickoff-api-weights.mjs";

const host = "127.0.0.1";
const port = Number(process.env.PICKOFF_RPS_PORT ?? "6566");
const k6Port = Number(process.env.PICKOFF_K6_PORT ?? (port === 6565 ? 6567 : 6565));
const maxRps = Number(process.env.PICKOFF_RPS_LIMIT ?? maxSupportedRps);

if (!Number.isInteger(port) || port < 1 || port > 65535) {
  throw new Error("PICKOFF_RPS_PORT에는 1~65535 사이의 정수를 지정하세요.");
}
if (!Number.isInteger(k6Port) || k6Port < 1 || k6Port > 65535 || k6Port === port) {
  throw new Error("PICKOFF_K6_PORT에는 제어기와 다른 1~65535 사이의 포트를 지정하세요.");
}
if (!Number.isInteger(maxRps) || maxRps < 1 || maxRps > maxSupportedRps) {
  throw new Error(`PICKOFF_RPS_LIMIT에는 1~${maxSupportedRps} 사이의 정수를 지정하세요.`);
}

const address = `${host}:${port}`;
const origin = new URL(`http://${address}`).origin;
const k6Address = `${host}:${k6Port}`;
const settingsFile = new URL("./pickoff-public-alb.json", import.meta.url);
const defaultWeights = validateApiWeights(JSON.parse(readFileSync(settingsFile, "utf8")).apiWeights);
const page = readFileSync(new URL("./pickoff-rps-dashboard.html", import.meta.url));
const pageScript = readFileSync(new URL("./pickoff-rps-dashboard.js", import.meta.url));

let targetRps = 0;
let weightsOverride = null;
let revision = Date.now();

const server = createServer(async (request, response) => {
  const allowedHost = request.headers.host === address || (port === 80 && request.headers.host === host);
  if (!allowedHost) {
    response.writeHead(404).end();
    return;
  }

  if (request.method === "GET" && request.url === "/rate") {
    const headers = {
      "X-Pickoff-Rps": String(targetRps),
      "X-Pickoff-Revision": String(revision),
      "Cache-Control": "no-store"
    };
    if (weightsOverride) headers["X-Pickoff-Api-Weights"] = JSON.stringify(weightsOverride);
    response.writeHead(200, headers).end();
    return;
  }

  if (request.method === "GET" && request.url === "/api/state") {
    const observed = await readK6Metrics();
    sendJson(response, 200, {
      targetRps,
      maxRps,
      revision,
      apiWeights: weightsOverride ?? observed?.applied?.weights ?? defaultWeights,
      hasOverride: weightsOverride !== null,
      observed,
      k6Address
    });
    return;
  }

  if (request.method === "PATCH" && request.url === "/api/settings") {
    await updateSettings(request, response);
    return;
  }

  if (request.method === "GET" && request.url === "/") {
    response.writeHead(200, {
      "Content-Type": "text/html; charset=utf-8",
      "Cache-Control": "no-store",
      "Content-Security-Policy": "default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"
    }).end(page);
    return;
  }

  if (request.method === "GET" && request.url === "/dashboard.js") {
    response.writeHead(200, {
      "Content-Type": "text/javascript; charset=utf-8",
      "Cache-Control": "no-store"
    }).end(pageScript);
    return;
  }

  response.writeHead(404).end();
});

function sendJson(response, status, body) {
  response.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Cache-Control": "no-store"
  }).end(JSON.stringify(body));
}

async function updateSettings(request, response) {
  if (request.headers.origin && request.headers.origin !== origin) {
    sendJson(response, 403, { error: "제어기 주소에서 설정을 변경하세요." });
    return;
  }
  if (request.headers["content-type"]?.split(";")[0].trim() !== "application/json") {
    sendJson(response, 415, { error: "JSON 설정을 보내세요." });
    return;
  }

  try {
    let body = "";
    for await (const chunk of request) {
      body += chunk;
      if (Buffer.byteLength(body) > 4096) throw new Error("설정 요청이 너무 큽니다.");
    }
    const patch = JSON.parse(body);
    if (!patch || typeof patch !== "object" || Array.isArray(patch)) {
      throw new Error("설정은 JSON 객체여야 합니다.");
    }
    const hasTarget = Object.hasOwn(patch, "targetRps");
    const hasWeights = Object.hasOwn(patch, "apiWeights");
    if ((!hasTarget && !hasWeights) || Object.keys(patch).some(key => key !== "targetRps" && key !== "apiWeights")) {
      throw new Error("변경할 목표 RPS 또는 API 가중치를 지정하세요.");
    }
    if (hasTarget && (!Number.isInteger(patch.targetRps) || patch.targetRps < 0 || patch.targetRps > maxRps)) {
      throw new Error(`목표 RPS에는 0~${maxRps} 사이의 정수를 지정하세요.`);
    }
    const nextWeights = hasWeights && patch.apiWeights !== null ? validateApiWeights(patch.apiWeights) : null;
    if (nextWeights?.fixtureDetail > 0) {
      const observed = await readK6Metrics();
      if (observed?.applied?.fixtureDetailReady === false) {
        sendJson(response, 409, { error: "현재 실행에는 경기 ID가 없습니다. k6를 종료한 뒤 상세 가중치를 지정하고 다시 실행하세요." });
        return;
      }
    }

    if (hasTarget) targetRps = patch.targetRps;
    if (hasWeights) weightsOverride = nextWeights;
    revision += 1;
    sendJson(response, 200, { revision });
  } catch (error) {
    sendJson(response, 400, { error: error instanceof SyntaxError ? "올바른 JSON 설정을 보내세요." : error.message });
  }
}

async function readK6Metrics() {
  try {
    const response = await fetch(`http://${k6Address}/v1/metrics`, {
      signal: AbortSignal.timeout(800),
      redirect: "error"
    });
    if (!response.ok) return null;
    const { data } = await response.json();
    const samples = new Map(data.map(metric => [metric.id, metric.attributes.sample]));
    const appliedRps = samples.get("pickoff_target_rps")?.value;
    const appliedRevision = samples.get("pickoff_settings_revision")?.value;
    const detailReady = samples.get("pickoff_fixture_detail_ready")?.value;
    const weights = Object.fromEntries(apiKeys.map(key => [key, samples.get(`pickoff_weight_${key}`)?.value]));
    const applied = Number.isFinite(appliedRps) && Number.isFinite(appliedRevision)
      && Object.values(weights).every(Number.isFinite) ? {
        targetRps: appliedRps,
        revision: appliedRevision,
        weights,
        fixtureDetailReady: detailReady === undefined ? null : Boolean(detailReady)
      } : null;
    return {
      applied,
      sampledAt: Date.now(),
      attempts: samples.get("pickoff_requests")?.count ?? 0,
      attemptsByApi: Object.fromEntries(apiKeys.map(key => [key, samples.get(`pickoff_requests_${key}`)?.count ?? 0]))
    };
  } catch {
    return null;
  }
}

server.on("error", error => {
  console.error(error.message);
  process.exitCode = 1;
});

server.listen(port, host, () => {
  console.log(`로컬 RPS 제어기 http://${address}`);
  console.log(`대시보드 연동용 k6 옵션 --address=${k6Address} -e CONTROL_URL=http://${address}`);
  console.log(`현재 목표 0 RPS. 이 터미널에 0~${maxRps} 사이의 정수를 입력하세요.`);
  const input = createInterface({ input: process.stdin, output: process.stdout });
  input.on("line", line => {
    const value = line.trim();
    if (value === "") return;
    if (!/^\d+$/.test(value) || Number(value) > maxRps) {
      console.error(`0~${maxRps} 사이의 정수를 입력하세요.`);
      return;
    }
    targetRps = Number(value);
    revision += 1;
    console.log(`목표 ${targetRps} RPS`);
  });
  input.once("SIGINT", () => input.close());
  input.once("close", () => {
    targetRps = 0;
    server.close();
  });
});
