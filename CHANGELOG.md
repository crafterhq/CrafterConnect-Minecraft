# Changelog

## 2.2.2

- In-game store and chest commands are now shown in English everywhere: `/crafter shop [category]` and
  `/crafter chest` (usage text, tab completion, the clickable "view chest" message and plugin.yml). The Turkish
  names `magaza` and `sandik` keep working as aliases, so existing setups and muscle memory are unaffected.
- plugin.yml website points to https://crafter.so.

## 2.2.1

- **Fix: PowerNukkitX 3.x did not load the plugin** ("The major version is not compatible"). PowerNukkitX 3 renamed
  its packages (`cn.nukkit` to `org.powernukkitx`), needs Java 21 and checks the plugin's `api` list per major
  version, so the Cloudburst Nukkit jar cannot work there. New jar `crafter-connect-pnx-<version>.jar` for
  PowerNukkitX 3.x (`api: ["3.0.0"]`, built against 3.0.6). `crafter-connect-nukkit-<version>.jar` stays the jar for
  Nukkit 1.x. Same features in both; the in-game store and chest use PowerNukkitX's form API in the new jar.
- Releases now ship five jars; building from source needs JDK 21 (only the `pnx` module targets Java 21).

## 2.2.0

- **New: Nukkit (Bedrock) module** `crafter-connect-nukkit-<version>.jar` for Cloudburst Nukkit (`1.0-SNAPSHOT`) and,
  source-compatible where the API allows, PowerNukkitX. Same core as Paper/Spigot: `/crafter connect <code>`,
  `disconnect`, `status`, `reload` (permission `crafter.admin`), WebSocket protocol 3 with HTTP and protocol 2
  fallbacks, persistent command queue with acknowledgements, online-only delivery, player join/quit events, online
  player list and server status, the same `config.yml` and language files.
- Players on Nukkit are reported as `minecraft_bedrock` with the Nukkit player name, and the identity now carries an
  optional `xuid` (Xbox user id from the login chain). Java platforms are unchanged: no `xuid` field is sent.
- In-game store and chest (`/crafter magaza`, `/crafter sandik`) use Bedrock forms instead of inventory menus.
- Core: `Platform.nativeBedrock()` and `Platform.xuidOf(UUID)` (both default to the old behaviour);
  `PlayerIdentity` gained an optional `xuid`; new `gui_chest_empty` message.
- Not on Nukkit yet: playtime/AFK reporting, the dashboard live console (`console.enabled`), PlaceholderAPI and tab completion.

## 2.1.1

- **Velocity fix:** 2.1.0 did not load on Velocity ("No implementation for Logger was bound") because SLF4J was
  relocated inside the jar. The Velocity jar now uses the proxy's own SLF4J. Paper/Spigot and BungeeCord are unchanged.

## 2.1.0

First public 2.x release (it includes the 2.0.0 changes below).

- **WebSocket protocol 3** (Crafter's game-agnostic protocol): the plugin connects to
  `/website/plugin/wss?protocol=3` with the server token in the `Authorization` header only, sends `hello` and waits
  for `welcome`. Capabilities: `players`, `player_online`, `server_status`, `store`, `player_stats` (Paper/Spigot with
  playtime on) and `console` (off by default, `console.enabled`).
- **Online-only delivery:** player joins, quits and a full `players.snapshot` after every connect tell Crafter who is
  online, so commands for offline players stay queued at Crafter and arrive when the player joins.
- **Batched acknowledgements:** results ready within 250 ms go in one `ack` message (up to 100 + 100). They leave
  `data/commands.json` only after Crafter confirms them and are resent in the next `hello` after a disconnect.
- **Never runs a command twice:** redelivered and replayed commands are checked against the persisted journal and the
  commands running right now, and only acknowledged again.
- **Requests from the dashboard:** is a player online, online player list, server status (players, version, TPS,
  uptime) and, when enabled, a live console with the command output.
- **Reconnects follow every close code:** jittered backoff (1 s doubling to 60 s), 5 min when the store is unavailable,
  at least 60 s when another server uses the same token (with a warning), and a full stop when the token is revoked.
  A silent connection is reset after 75 s.
- **HTTP fallback:** after 3 failed WebSocket handshakes (proxy or firewall without WebSocket support) the plugin
  long-polls over HTTPS and tries the WebSocket again every 5 minutes, without losing or repeating commands.
- **Older Crafter versions:** when Crafter answers in protocol 2 (or closes with `4004`) the plugin uses the 2.0
  protocol and tries protocol 3 again after 30 minutes. `protocol: 2` in `config.yml` forces the 2.0 protocol.
- `/crafter status` shows the transport (WebSocket protocol 3, HTTP, or protocol 2).
- In-game store, chest, PlaceholderAPI placeholders, playtime and Velocity/BungeeCord work over every transport.

## 2.0.0

- **Setup with a connection code:** `/crafter connect <code>`. No website ID, secret or server ID to copy. The
  per-server token (`cct_…`) is written to `config.yml` with owner-only permissions and is never logged.
- New commands: `/crafter connect`, `/crafter disconnect`; `/crafter status` shows the store, server ID, version and
  pending commands.
- **BungeeCord / Waterfall** support (new module). **Folia** support for Paper/Spigot.
- **Bedrock (Geyser/Floodgate):** the Floodgate prefix is read and reported to Crafter; prefixed Bedrock names,
  including names with spaces, are delivered.
- **Durable queue:** offline-player commands, executed command ids and unsent confirmations are stored in
  `data/commands.json`. The same command never runs twice.
- Commands run in order without blocking the main thread; reconnects use exponential backoff.
- Command guard: allowed command prefixes (local + dashboard), control characters and player name checks.
- The server reports its status (online players) every 30 seconds.
- The 1.x "disable the plugin 7 days after a new release" behaviour is removed; a console warning is shown when the
  version is below the minimum.
- Existing installs (`website-id`, `plugin-secret`, `server-id`) keep working after the update.
- **Playtime (Paper/Spigot):** taken from the game's own statistic (`PLAY_ONE_MINUTE`) every 5 minutes, on join and
  on quit; AFK time is counted separately (Essentials, CMI or an idle threshold). Queued in `data/playtime.json`
  while offline; a crash neither loses nor inflates playtime. Velocity/BungeeCord do not report playtime.
  Settings: `playtime.*`.
