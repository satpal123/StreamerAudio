// Netlify function for guest discovery. Credentials stay in the function environment.
const { fetchTwitchStreams } = require("./_lib/twitch-streams");
const headers = { "Content-Type": "application/json" };
const json = (statusCode, body) => ({ statusCode, headers, body: JSON.stringify(body) });

exports.handler = async (event) => {
  if (event.httpMethod !== "GET") return json(405, { error: "Use GET" });
  const { language, game_id: gameId, cursor, first = "50" } = event.queryStringParameters || {};
  const count = Number(first);
  if (!language || !/^(?:[a-z]{2}|other)$/.test(language)) {
    return json(400, { error: "A Twitch language code is required" });
  }
  if (gameId != null && !/^\d+$/.test(gameId)) {
    return json(400, { error: "Invalid game_id" });
  }
  if (!Number.isInteger(count) || count < 1 || count > 100) {
    return json(400, { error: "first must be between 1 and 100" });
  }

  const params = new URLSearchParams({ language, first: String(count) });
  if (gameId) params.set("game_id", gameId);
  if (cursor) params.set("after", cursor);

  try {
    const response = await fetchTwitchStreams(params);
    if (response.status === 503) return json(503, { error: "Guest discovery is unavailable" });
    if (!response.ok) {
      const status = [400, 429].includes(response.status) ? response.status : 502;
      return json(status, { error: "Twitch could not load streams for this language" });
    }
    const result = await response.json();

    return json(200, {
      data: result.data.map((stream) => ({
        id: stream.id,
        user_login: stream.user_login,
        user_name: stream.user_name,
        title: stream.title,
        viewer_count: stream.viewer_count,
        thumbnail_url: stream.thumbnail_url.replace("{width}", "480").replace("{height}", "270"),
        started_at: stream.started_at,
        gameName: stream.game_name,
      })),
      pagination: { cursor: result.pagination?.cursor || null },
    });
  } catch {
    return json(502, { error: "Guest discovery is unavailable" });
  }
};
