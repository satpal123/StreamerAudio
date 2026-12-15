# Guest language filter

Copy `streams-by-language.js`, `live-channels.js` and the `_lib` directory into the Twitch backend's configured Netlify functions directory alongside `top-streams.js` and `channels.js`. Keep the existing functions, public pages and App Links files in that deployment.

The function uses the backend's `TWITCH_CLIENT_ID` and `TWITCH_CLIENT_SECRET` environment variables. Deploy it before distributing an Android build with the guest language filter.

Verify the new function with a GET request to `/.netlify/functions/streams-by-language?language=fr&first=5`. To check a category, include its Twitch `game_id`. The returned pagination cursor is specific to that language and category.

Verify the saved-channel status endpoint with `/.netlify/functions/live-channels?user_login=twitch&user_login=monstercat`. It returns the requested logins Twitch currently reports as live. A failed lookup leaves the channel status unavailable in the app.
