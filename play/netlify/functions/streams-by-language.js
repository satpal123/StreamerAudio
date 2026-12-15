// Netlify function for guest discovery. Credentials stay in the function environment.
const headers = { "Content-Type": "application/json" };
const json = (statusCode, body) => ({ statusCode, headers, body: JSON.stringify(body) });

let cachedToken;
let tokenExpiry = 0;

async function getAppToken(clientId, clientSecret) {
  if (cachedToken && Date.now() < tokenExpiry - 30_000) return cachedToken;

  const response = await fetch("https://id.twitch.tv/oauth2/token", {
    method: "POST",
    body: new URLSearchParams({
      client_id: clientId,
      client_secret: clientSecret,
      grant_type: "client_credentials",
    }),
  });
  if (!response.ok) throw new Error("Twitch app authentication failed");
  const token = await response.json();
  if (!token.access_token) throw new Error("Twitch returned no app access token");

  cachedToken = token.access_token;
  tokenExpiry = Date.now() + Number(token.expires_in) * 1000;
  return cachedToken;
}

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

  const clientId = process.env.TWITCH_CLIENT_ID;
  const clientSecret = process.env.TWITCH_CLIENT_SECRET;
  if (!clientId || !clientSecret) return json(503, { error: "Guest discovery is unavailable" });

  const url = new URL("https://api.twitch.tv/helix/streams");
  url.searchParams.set("language", language);
  url.searchParams.set("first", String(count));
  if (gameId) url.searchParams.set("game_id", gameId);
  if (cursor) url.searchParams.set("after", cursor);

  try {
    const fetchStreams = async () => fetch(url, {
      headers: { "Client-Id": clientId, Authorization: `Bearer ${await getAppToken(clientId, clientSecret)}` },
    });
    let response = await fetchStreams();
    if (response.status === 401) {
      cachedToken = undefined;
      response = await fetchStreams();
    }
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
