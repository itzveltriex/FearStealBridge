# FearSteal Bridge — Paper 1.21.11

FearSteal Bridge tracks real Paper server joins/leaves and exposes authenticated JSON endpoints for the FearSteal website.

## Important architecture note

The plugin is the Minecraft-side component, not a complete shared website database. The currently supplied FearSteal HTML stores accounts in browser `localStorage`, which is isolated per browser/device. For all visitors to see the same registered-member list and leaderboard, connect the website to a shared backend (for example, a small HTTPS API + SQL database). Do not put the bridge token in public browser JavaScript; keep it on that backend. The backend should fetch the plugin API server-to-server and publish only safe public fields.

## Install

1. Stop the Paper server.
2. Copy `FearStealBridge-1.0.1.jar` into `plugins/`.
3. Start once to generate `plugins/FearStealBridge/config.yml`.
4. Stop the server and set `api.token` to a random secret of at least 32 characters.
5. Keep `api.bind: 127.0.0.1` when using a reverse proxy on the same machine. Restart the server.
6. Put the JAR on the server only. Never upload the token or JAR config to a public website.

## API

All routes except health require `X-FS-Token: <secret>` and GET.

- `GET /api/v1/health` — basic process health (no token)
- `GET /api/v1/server` — online, MOTD, version, player count, max players, server icon data URI
- `GET /api/v1/players` — tracked player UUID, username, online, firstSeen, lastSeen, coins and purchases
- `GET /api/v1/player/{uuid}` — one tracked player
- `GET /api/v1/leaderboard` — topCoins and topPurchases arrays

The API binds to `127.0.0.1:8765` by default. For an HTTPS website, use an HTTPS reverse proxy or a backend service to call this local endpoint. Do not expose the plain HTTP listener directly to the public internet.

## Commands

- `/fsbridge help`
- `/fsbridge setcoins <player> <amount>`
- `/fsbridge addcoins <player> <amount>`
- `/fsbridge addpurchase <player>`

Requires `fearstealbridge.admin` (OP by default). Coins and purchase counts are plugin-managed counters; they do not automatically read an economy/shop plugin. Add an integration or call the command from your purchase workflow.

## Account registration and linking

Join events provide verified Minecraft UUIDs for players who actually join the server. They do not prove that a website account owns a Minecraft account unless you add a one-time in-game linking challenge. Do not trust a username typed into the website as proof of ownership. The production backend should issue a short-lived code, the player should run an in-game `/fsbridge link <code>` command, and the backend should then bind the website account to the UUID. This first release does not implement that web-account challenge flow.


## 1.0.1 startup fix

Player storage is initialized before startup operations, and shutdown now safely handles partial startup failures. If startup fails, the original startup exception is logged rather than being hidden by a secondary NullPointerException during disable.
