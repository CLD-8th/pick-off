import { sleep } from "k6";
import exec from "k6/execution";
import http from "k6/http";
import { Counter, Gauge, Trend } from "k6/metrics";
import { apiKeys, maxSupportedRps, validateApiWeights } from "./pickoff-api-weights.mjs";

const publicApis = {
  fixtures: {
    name: "/api/v1/fixtures",
    path: ({ fixtureDate }) => `/api/v1/fixtures?date=${fixtureDate}`
  },
  fixtureDetail: {
    name: "/api/v1/fixtures/{fixtureId}",
    path: ({ fixtureIds }) => {
      const id = fixtureIds[Math.floor(Math.random() * fixtureIds.length)];
      return `/api/v1/fixtures/${id}`;
    }
  },
  leagues: { name: "/api/v1/leagues", path: () => "/api/v1/leagues" },
  leaderboard: { name: "/api/v1/leaderboard", path: () => "/api/v1/leaderboard" }
};

const configFile = __ENV.CONFIG_FILE || "./pickoff-public-alb.json";
const config = JSON.parse(open(configFile));
const baseUrl = (__ENV.BASE_URL ?? "").trim().replace(/\/+$/, "");
const controlUrl = (__ENV.CONTROL_URL ?? "").trim().replace(/\/+$/, "");
const liveDuration = __ENV.LIVE_DURATION?.trim() || "30m";
const batchesPerSecond = 200;
const maxBatchSize = Math.ceil(maxSupportedRps / batchesPerSecond);
const fixtureIdPattern = /^[1-9][0-9]{0,19}$/;
const timeout = "20s";

if (!/^https?:\/\/[^\s/?#@]+$/i.test(baseUrl)) {
  throw new Error("BASE_URL에 스킴과 호스트만 지정하세요. 예를 들어 https://pickoff.<base_domain> 입니다.");
}
if (controlUrl) {
  const address = /^http:\/\/127\.0\.0\.1:([1-9]\d{0,4})$/.exec(controlUrl);
  if (!address || Number(address[1]) > 65535) {
    throw new Error("CONTROL_URL에는 로컬 제어기 주소를 지정하세요. 예를 들어 http://127.0.0.1:6566 입니다.");
  }
}
if (!config || typeof config !== "object" || Array.isArray(config)) {
  throw new Error("설정 파일은 JSON 객체여야 합니다.");
}
if (config.fixtureDate != null && !isCalendarDate(config.fixtureDate)) {
  throw new Error("fixtureDate는 YYYY-MM-DD 형식의 유효한 날짜여야 합니다.");
}

const baselineWeights = validateApiWeights(config.apiWeights);
const baselinePlan = requestPlan(baselineWeights);
let activePlan = baselinePlan;
let activeRevision;
let activeDetailAvailability;

if (!Number.isFinite(config.maxFailedRate) || config.maxFailedRate < 0 || config.maxFailedRate > 1) {
  throw new Error("maxFailedRate는 0과 1 사이의 실패율이어야 합니다.");
}

const pickoffRequests = controlUrl && new Counter("pickoff_requests");
const pickoffDuration = controlUrl && new Trend("pickoff_request_duration", true);
const targetRpsMetric = controlUrl && new Gauge("pickoff_target_rps");
const revisionMetric = controlUrl && new Gauge("pickoff_settings_revision");
const detailReadyMetric = controlUrl && new Gauge("pickoff_fixture_detail_ready");
const apiMetrics = controlUrl && Object.fromEntries(apiKeys.map(key => [key, {
  weight: new Gauge(`pickoff_weight_${key}`),
  attempts: new Counter(`pickoff_requests_${key}`)
}]));
const controlParams = {
  timeout: "4s",
  tags: { name: "pickoff_rps_control", phase: "control" }
};
http.setResponseCallback(http.expectedStatuses(200));

export const options = {
  discardResponseBodies: true,
  maxRedirects: 0,
  ...(controlUrl ? { setupTimeout: liveDuration, batch: maxBatchSize, batchPerHost: maxBatchSize } : {}),
  scenarios: {
    publicApi: controlUrl ? liveScenario() : stagedScenario()
  },
  thresholds: {
    "http_req_failed{phase:load}": [{
      threshold: `rate<=${config.maxFailedRate}`,
      abortOnFail: true,
      delayAbortEval: "30s"
    }]
  }
};

export function setup() {
  // 모든 VU가 한 번 선택한 한국 날짜와 경기 목록을 공유한다.
  const fixtureDate = config.fixtureDate ?? new Date(Date.now() + 9 * 60 * 60 * 1000).toISOString().slice(0, 10);
  if (controlUrl) {
    // 0 RPS에서는 시작 시 경기 목록 조회도 대기한다.
    let rps = readLiveSettings();
    while (activePlan.weights.fixtureDetail > 0 && rps === 0) {
      sleep(0.05);
      rps = readLiveSettings();
    }
  }
  if (activePlan.weights.fixtureDetail === 0) {
    return { fixtureDate };
  }

  const list = publicApis.fixtures;
  const response = http.get(baseUrl + list.path({ fixtureDate }), {
    responseType: "text",
    timeout,
    tags: { name: list.name, api: "fixtures", phase: "setup" }
  });
  if (response.status !== 200) {
    throw new Error(`상세 조회용 경기 목록 확인 실패 (HTTP ${response.status}, fixtureDate=${fixtureDate})`);
  }
  const items = response.json("items");
  if (!Array.isArray(items)) {
    throw new Error("경기 목록 응답에 items 배열이 없습니다.");
  }
  const fixtureIds = items.map(item => item?.fixtureId)
    .filter(id => typeof id === "string" && fixtureIdPattern.test(id));
  if (fixtureIds.length === 0) {
    throw new Error(`${fixtureDate}에 상세 조회할 경기가 없습니다. fixtureDate를 바꾸거나 fixtureDetail 가중치를 0으로 설정하세요.`);
  }
  return { fixtureDate, fixtureIds };
}

export default function (data) {
  if (!controlUrl) {
    const { url, params } = weightedRequest(data, baselinePlan);
    http.get(url, params);
    return;
  }

  const rps = readLiveSettings(Boolean(data.fixtureIds?.length));
  const slot = exec.scenario.iterationInTest % batchesPerSecond;
  // 초당 요청 수를 각 슬롯에 배분한다. 예를 들어 1 RPS이면 200개 중 하나만 요청을 시작한다.
  const size = Math.floor((slot + 1) * rps / batchesPerSecond) - Math.floor(slot * rps / batchesPerSecond);
  if (size === 0 || activePlan.totalWeight === 0) return;

  const requests = [];
  const countsByTags = new Map();
  for (let index = 0; index < size; index += 1) {
    const request = weightedRequest(data, activePlan);
    const { tags } = request.params;
    requests.push(request);
    countsByTags.set(tags, (countsByTags.get(tags) ?? 0) + 1);
  }
  for (const [tags, count] of countsByTags) {
    pickoffRequests.add(count, tags);
    apiMetrics[tags.api].attempts.add(count);
  }
  const responses = http.batch(requests);
  for (let index = 0; index < responses.length; index += 1) {
    pickoffDuration.add(responses[index].timings.duration, requests[index].params.tags);
  }
}

function requestPlan(weights) {
  const weightedApis = [];
  let totalWeight = 0;
  for (const [key, weight] of Object.entries(weights)) {
    if (weight === 0) continue;
    const api = publicApis[key];
    totalWeight += weight;
    weightedApis.push({
      api,
      upperBound: totalWeight,
      params: { timeout, tags: { name: api.name, api: key, phase: "load" } }
    });
  }
  return { weights, weightedApis, totalWeight };
}

function weightedRequest(data, { weightedApis, totalWeight }) {
  const pick = Math.random() * totalWeight;
  const { api, params } = weightedApis.find(item => pick < item.upperBound) ?? weightedApis[weightedApis.length - 1];
  return { method: "GET", url: baseUrl + api.path(data), params };
}

function readLiveSettings(detailAvailable) {
  const response = http.get(controlUrl + "/rate", controlParams);
  const rateHeader = response.headers["X-Pickoff-Rps"];
  const rps = Number(rateHeader);
  if (response.status !== 200 || !rateHeader || !Number.isInteger(rps) || rps < 0 || rps > maxSupportedRps) {
    exec.test.abort(`로컬 제어기에서 목표 RPS를 읽을 수 없습니다 (${response.error || response.status}).`);
  }

  const revision = Number(response.headers["X-Pickoff-Revision"] ?? 0);
  if (!Number.isSafeInteger(revision) || revision < 0) exec.test.abort("제어기 설정 버전이 올바르지 않습니다.");
  if (activeRevision !== revision || activeDetailAvailability !== detailAvailable) {
    const override = response.headers["X-Pickoff-Api-Weights"];
    let weights;
    try {
      weights = override ? validateApiWeights(JSON.parse(override)) : { ...baselineWeights };
    } catch (error) {
      exec.test.abort(`로컬 제어기의 API 가중치를 읽을 수 없습니다 (${error.message}).`);
    }
    if (detailAvailable === false) weights.fixtureDetail = 0;
    activePlan = requestPlan(weights);
    activeRevision = revision;
    activeDetailAvailability = detailAvailable;
  }
  targetRpsMetric.add(rps);
  for (const key of apiKeys) apiMetrics[key].weight.add(activePlan.weights[key]);
  if (detailAvailable !== undefined) detailReadyMetric.add(Number(detailAvailable));
  revisionMetric.add(revision);
  return rps;
}

function liveScenario() {
  const preAllocatedVUs = integerAtLeast(config.livePreAllocatedVUs ?? config.maxVUs, "livePreAllocatedVUs", 1);
  const maxVUs = integerAtLeast(config.liveMaxVUs ?? preAllocatedVUs, "liveMaxVUs", preAllocatedVUs);
  return {
    executor: "constant-arrival-rate",
    rate: batchesPerSecond,
    timeUnit: "1s",
    preAllocatedVUs,
    maxVUs,
    duration: liveDuration
  };
}

function stagedScenario() {
  if (!Array.isArray(config.stages) || config.stages.length === 0) {
    throw new Error("stages에 요청률 단계를 하나 이상 지정하세요.");
  }
  const startRate = integerAtLeast(config.startRps, "startRps", 0);
  const stages = config.stages.map((stage, index) => {
    if (typeof stage?.duration !== "string" || !stage.duration.trim()) {
      throw new Error(`stages[${index}].duration에 2m 같은 기간을 지정하세요.`);
    }
    return {
      duration: stage.duration,
      target: integerAtLeast(stage.rps, `stages[${index}].rps`, 0)
    };
  });
  if (startRate === 0 && stages.every(stage => stage.target === 0)) {
    throw new Error("시작 요청률 또는 단계별 요청률 중 하나는 0보다 커야 합니다.");
  }
  const preAllocatedVUs = integerAtLeast(config.preAllocatedVUs, "preAllocatedVUs", 1);
  return {
    executor: "ramping-arrival-rate",
    timeUnit: "1s",
    startRate,
    stages,
    preAllocatedVUs,
    maxVUs: integerAtLeast(config.maxVUs, "maxVUs", preAllocatedVUs)
  };
}

function integerAtLeast(value, name, minimum) {
  if (!Number.isSafeInteger(value) || value < minimum) {
    throw new Error(`${name}에 ${minimum} 이상의 정수를 지정하세요.`);
  }
  return value;
}

function isCalendarDate(value) {
  if (typeof value !== "string" || !/^\d{4}-\d{2}-\d{2}$/.test(value)) return false;
  const date = new Date(`${value}T00:00:00Z`);
  return !Number.isNaN(date.getTime()) && date.toISOString().slice(0, 10) === value;
}
