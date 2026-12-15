const { fetchTwitchStreams } = require("./_lib/twitch-streams");
const headers = { "Content-Type": "application/json", "Cache-Control": "no-store" };
const json = (statusCode, body) => ({ statusCode, headers, body: JSON.stringify(body) });

exports.handler = async (event) => {
  if (event.httpMethod !== "GET") return json(405, { error: "Use GET" });
  const readList = (key) => event.multiValueQueryStringParameters?.[key] ??
    (event.queryStringParameters?.[key] ? [event.queryStringParameters[key]] : []);
  const logins = readList("user_login");
  const ids = readList("user_id");
  const byId = ids.length > 0;
  const values = byId ? ids : logins;
  const format = byId ? /^\d{1,20}$/ : /^[a-z0-9_]{1,25}$/;
  if (!values.length || values.length > 100 || (byId && logins.length) ||
      values.some((value) => !format.test(value))) {
    return json(400, { error: "Provide up to 100 logins or broadcaster IDs" });
  }

  const key = byId ? "user_id" : "user_login";
  const params = new URLSearchParams({ first: "100" });
  for (const value of new Set(values)) params.append(key, value);
  try {
    const response = await fetchTwitchStreams(params);
    if (!response.ok) {
      const status = [400, 429, 503].includes(response.status) ? response.status : 502;
      return json(status, { error: "Channel status is unavailable" });
    }
    const result = await response.json();
    if (result.pagination?.cursor) return json(502, { error: "Channel status results were incomplete" });
    return json(200, { live: result.data.map((stream) => stream[key]) });
  } catch {
    return json(502, { error: "Channel status is unavailable" });
  }
};
