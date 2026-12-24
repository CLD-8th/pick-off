export const apiKeys = ["fixtures", "fixtureDetail", "leagues", "leaderboard"];
export const maxSupportedRps = 1_000_000;

export function validateApiWeights(input) {
  if (!input || typeof input !== "object" || Array.isArray(input)) {
    throw new Error("API별 가중치를 지정하세요.");
  }

  const weights = Object.fromEntries(apiKeys.map(key => [key, 0]));
  let total = 0;
  for (const [key, weight] of Object.entries(input)) {
    if (!Object.hasOwn(weights, key)) {
      throw new Error(`알 수 없는 API 가중치 항목 ${key}`);
    }
    if (!Number.isFinite(weight) || weight < 0) {
      throw new Error(`apiWeights.${key}는 0 이상의 수여야 합니다.`);
    }
    weights[key] = weight;
    total += weight;
  }
  if (!Number.isFinite(total) || total <= 0) {
    throw new Error("API 가중치 합계는 0보다 큰 유한한 수여야 합니다.");
  }
  return weights;
}
