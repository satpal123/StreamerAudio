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

exports.fetchTwitchStreams = async (params) => {
  const clientId = process.env.TWITCH_CLIENT_ID;
  const clientSecret = process.env.TWITCH_CLIENT_SECRET;
  if (!clientId || !clientSecret) return { ok: false, status: 503 };

  const url = new URL("https://api.twitch.tv/helix/streams");
  url.search = params.toString();
  const request = async () => fetch(url, {
    headers: {
      "Client-Id": clientId,
      Authorization: `Bearer ${await getAppToken(clientId, clientSecret)}`,
    },
  });
  const response = await request();
  if (response.status !== 401) return response;

  cachedToken = undefined;
  return request();
};
