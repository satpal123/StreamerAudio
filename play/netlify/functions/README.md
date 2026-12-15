# Guest language filter

Copy `streams-by-language.js` into the existing Twitch backend's configured Netlify functions directory alongside `top-streams.js` and `channels.js`. Keep the existing functions, public pages and App Links files in that deployment.

The function uses the backend's `TWITCH_CLIENT_ID` and `TWITCH_CLIENT_SECRET` environment variables. Deploy it before distributing an Android build with the guest language filter.

Verify the new function with a GET request to `/.netlify/functions/streams-by-language?language=fr&first=5`. To check a category, include its Twitch `game_id`. The returned pagination cursor is specific to that language and category.
