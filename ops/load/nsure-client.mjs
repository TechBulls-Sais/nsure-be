// Shared HTTP client for the load harness and the synthetic journey probe: signs in the way the apps do (staff with
// the one-time code, customers with a password) and times each call. Node 18+ (global fetch), no dependencies.
export function client(baseUrl, { timeoutMs = 30000 } = {}) {
  const base = baseUrl.replace(/\/+$/, "");

  async function call(method, path, { token, basic, body, headers = {} } = {}) {
    const h = { Accept: "application/json", ...headers };
    if (token) h.Authorization = `Bearer ${token}`;
    if (basic) h.Authorization = `Basic ${Buffer.from(basic).toString("base64")}`;
    if (body !== undefined) h["Content-Type"] = "application/json";
    const started = performance.now();
    let status = 0;
    let data = null;
    let error = null;
    try {
      const res = await fetch(base + path, {
        method,
        headers: h,
        body: body === undefined ? undefined : JSON.stringify(body),
        signal: AbortSignal.timeout(timeoutMs),
      });
      status = res.status;
      const text = await res.text();
      try {
        data = text ? JSON.parse(text) : null;
      } catch {
        data = text;
      }
    } catch (e) {
      error = e.name === "TimeoutError" ? `timeout after ${timeoutMs} ms` : e.message;
    }
    return { status, data, error, ms: performance.now() - started };
  }

  /**
   * Staff and partners: password, then the one-time code. A dev/demo backend returns the demo code with the
   * challenge; elsewhere set NSURE_ONE_TIME_CODE (a load or probe account on a real installation needs its own
   * code delivery or a dedicated non-desk account).
   */
  async function signIn(username, password) {
    const first = await call("POST", "/auth/session", { basic: `${username}:${password}` });
    if (first.status !== 200) throw new Error(`sign-in ${username}: HTTP ${first.status} ${first.error || ""}`);
    if (!first.data?.secondFactorRequired) return { token: first.data.token, ms: first.ms };
    const code = process.env.NSURE_ONE_TIME_CODE || first.data.demoCode;
    if (!code) throw new Error(`sign-in ${username}: one-time code required (set NSURE_ONE_TIME_CODE)`);
    const second = await call("POST", "/auth/session/verify", { body: { challenge: first.data.challenge, code } });
    if (second.status !== 200) throw new Error(`sign-in ${username}: code refused, HTTP ${second.status}`);
    return { token: second.data.token, ms: first.ms + second.ms };
  }

  return { call, signIn, base };
}

/** Percentile of a sorted array (nearest rank). */
export function percentile(sorted, p) {
  if (!sorted.length) return null;
  const rank = Math.ceil((p / 100) * sorted.length) - 1;
  return sorted[Math.min(sorted.length - 1, Math.max(0, rank))];
}

export function summarise(samples) {
  const sorted = samples.map((s) => s.ms).sort((a, b) => a - b);
  const errors = samples.filter((s) => !s.ok).length;
  const round = (v) => (v == null ? null : Math.round(v));
  return {
    count: samples.length,
    errors,
    errorRate: samples.length ? errors / samples.length : 0,
    p50: round(percentile(sorted, 50)),
    p95: round(percentile(sorted, 95)),
    p99: round(percentile(sorted, 99)),
    max: round(sorted[sorted.length - 1]),
  };
}
