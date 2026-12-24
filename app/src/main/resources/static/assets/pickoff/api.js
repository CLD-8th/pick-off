function parseBody(body) {
  return JSON.parse(body, (key, value, context) => {
    if (key === "stakePoints" && context?.source && /^[0-9]+$/.test(context.source)) {
      return context.source;
    }
    return value;
  });
}

export async function read(path, options, readBody = response => response.text().then(parseBody)) {
  const response = await fetch(path, {
    credentials: "same-origin", signal: AbortSignal.timeout(8000), ...options
  });
  if (!response.ok) {
    const problem = response.headers.get("content-type")?.includes("json")
      ? await response.json().catch(() => null) : null;
    const retryAfter = response.status === 503 ? response.headers.get("retry-after")?.trim() : null;
    const retryAt = retryAfter && /^\d+$/.test(retryAfter)
      ? Date.now() + Number(retryAfter) * 1_000 : Date.parse(retryAfter);
    throw Object.assign(new Error("Pickoff API request failed"), {
      status: response.status, code: problem?.code, retryAt: Number.isFinite(retryAt) ? retryAt : 0
    });
  }
  return response.status === 204 ? null : readBody(response);
}
