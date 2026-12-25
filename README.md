# CrafterConnect

CrafterConnect is a high-performance, real-time delivery, store and chest integration plugin for game servers that run on the **crafter.net.tr** platform.

## ⚠️ Important Security Notice (Critical)

CrafterConnect identifies players and acts on their behalf directly by the **username** they join the server with. Therefore:

- **Premium servers:** The plugin is only fully secure on original (premium) servers.
- **Cracked servers:** If your server is "cracked", you **must** run this plugin behind `AuthMe`, `LimboAuth` or a similar authentication plugin.
- **Risk:** On servers without authentication, a player can join with someone else's name and claim the items in that player's chest or spend their credit. Crafter cannot be held responsible for this.

---

## 🚀 Installation and Usage (2.1)

### 1. Install the plugin

| Platform | File | Folder |
| :-- | :-- | :-- |
| Paper / Spigot / Folia (1.18+) | `crafter-connect-spigot-2.2.1.jar` | the server's `plugins/` folder |
| Velocity | `crafter-connect-velocity-2.2.1.jar` | the proxy's `plugins/` folder |
| BungeeCord / Waterfall | `crafter-connect-bungee-2.2.1.jar` | the proxy's `plugins/` folder |
| Nukkit 1.x (Cloudburst Nukkit, Bedrock) | `crafter-connect-nukkit-2.2.1.jar` | the server's `plugins/` folder |
| PowerNukkitX 3.x (Bedrock, Java 21) | `crafter-connect-pnx-2.2.1.jar` | the server's `plugins/` folder |

Download the jars from [GitHub Releases](https://github.com/crafterhq/CrafterConnect-Minecraft/releases). Java 17 or newer (PowerNukkitX 3.x: Java 21). Building from source needs JDK 21 (the PowerNukkitX module targets Java 21; the other modules still target Java 17).

On a proxy, delivery commands run on the proxy console. For commands that must run on a backend server (e.g. `give`),
install the Paper plugin on the backend servers as well; each install connects to Crafter as a separate server. If the
proxy also runs the plugin, set `report-players: false` in the backend servers' `config.yml` (so players are not counted twice).

### Nukkit and PowerNukkitX (Bedrock)

**Supported: Nukkit 1.x, PowerNukkitX 3.x.** The two servers have incompatible plugin APIs (PowerNukkitX 3 renamed
every `cn.nukkit` package to `org.powernukkitx`, requires Java 21 and has its own form API), and a plugin's `api`
list is checked per major version, so there is one jar for each:

| Server | Jar | Plugin `api` |
| :-- | :-- | :-- |
| Cloudburst Nukkit 1.x (`cn.nukkit:nukkit:1.0-SNAPSHOT`) | `crafter-connect-nukkit-<version>.jar` | `1.0.0` |
| PowerNukkitX 3.x (built against 3.0.6) | `crafter-connect-pnx-<version>.jar` | `3.0.0` |

Installing the Nukkit jar on PowerNukkitX 3 fails with "The major version is not compatible"; use the `pnx` jar there.
PowerNukkitX 1.x and 2.x were not tested; try the `nukkit` jar there.

Both use the same connection, queue and security code as Paper/Spigot.

- **Install:** put the jar for your server in `plugins/`, start the server, then run
  `/crafter connect XXXX-XXXX` from the console. Config lives in `plugins/CrafterConnect/config.yml`, messages in
  `plugins/CrafterConnect/lang/`; both have the same keys as on Paper/Spigot.
- **PowerNukkitX:** start it the way PowerNukkitX documents (its launcher adds the `--add-opens java.base/java.lang`
  flags that its event system needs; a plain `java -jar` does not).
- **Identity:** every player is a Bedrock player and is reported as `minecraft_bedrock` with the player name
  (spaces allowed, no Floodgate prefix needed) and the Xbox user id (`xuid`) when the player signed in with Xbox Live.
  Delivery commands use `%player%` (and the backend fills `%username%`, `%xuid%`); a name with spaces is passed as one
  double-quoted argument, which the Nukkit command parser understands.
- **Store and chest:** `/crafter shop [category]` and `/crafter chest` open Bedrock forms (there is no inventory GUI
  for plugins). Permissions `crafter.shop` and `crafter.chest` as on Paper/Spigot.
- **Not supported yet:** playtime and AFK reporting, the dashboard live console (`console.enabled`, no output capture),
  PlaceholderAPI, tab completion.
- The platform id sent to Crafter is `nukkit` for both jars.

### 2. Connect

1. In the dashboard, create a connection code with **Settings → Servers → Connect a server** (valid for 15 minutes, single use).
2. Run in the console (or in game with the `crafter.admin` permission):

```text
/crafter connect K7QM-4XPD
```

The plugin registers itself, writes the server-specific **server token** (`cct_…`) to `config.yml` and restricts the
file's permissions to the server user only (600). The token is never written to logs or chat. You do not need to copy a
website ID, secret or server ID. If the machine changes or the token has leaked, create a new code with **Reconnect** in
the dashboard and run the same command; the old token is invalidated immediately.

**Legacy installs:** If `website-id`, `plugin-secret` and `server-id` are set and `server-token` is empty, the plugin
keeps connecting the old way and shows a console warning asking you to create a new code in the dashboard and run
`/crafter connect`.

### 3. Configuration (`config.yml`)

```yaml
api-url: "api.crafter.net.tr"
server-token: ""                 # written by /crafter connect; do not edit or share
language: "tr"                   # tr or en
allowed-command-prefixes: []     # if set, only commands starting with these prefixes run (e.g. ["lp user", "give"])
report-players: true             # false on servers behind a proxy
console:
  enabled: false                 # true: the dashboard's live console may run console commands here (Paper/Spigot)
debug-mode: false
protocol: auto                   # auto (recommended) or 2 (always the 2.0 protocol)
```

### 4. Commands and permissions

| Command | Permission | Description |
| :-- | :-- | :-- |
| `/crafter connect <code>` | `crafter.admin` | Connects the server to Crafter with a connection code (also works from the console). |
| `/crafter disconnect` | `crafter.admin` | Disconnects and removes the server token. |
| `/crafter status` | `crafter.admin` | Connection, transport, store, server ID, version and pending commands. |
| `/crafter reload` | `crafter.admin` | Reloads the config and language files and reconnects. |
| `/crafter shop [category]` | `crafter.shop` | In-game store (Paper/Spigot). Turkish alias: `magaza`. |
| `/crafter chest` | `crafter.chest` | Chest of purchased items (Paper/Spigot). Turkish alias: `sandik`. |

> [!NOTE]
> To give these permissions to all players by default, add `crafter.shop` and `crafter.chest` to the `default` group with a plugin such as LuckPerms.

### 5. Delivery and security

- **Persistent queue:** If the player is offline, the command waits in `plugins/CrafterConnect/data/commands.json` and
  runs when the player joins (name is case-insensitive; by UUID for Microsoft-verified players). Commands that arrive while
  the server is down are kept by Crafter and sent in order once the server connects.
- **Run once:** Every command's `commandId` is stored; if the same command arrives again it is not run, only the
  acknowledgement is repeated. Acknowledgements are written to disk while disconnected and sent once connected.
- **Command protection:**
  - The player name (`player` and the `%player%` filled in by the plugin) must follow the Java (`[A-Za-z0-9_]{1,16}`) or
    Bedrock/Floodgate (`.` prefix, single spaces between words) rule. This rule applies only to the player name; apart from
    spaces the name cannot contain quotes or characters such as `; & | $ @ %`.
  - Line breaks and control characters are rejected anywhere in the command text. Characters such as `;` in the command
    itself are not rejected (the seller writes the command; the Bukkit console does not split commands on `;`).
  - If both `allowed-command-prefixes` and the list in the dashboard are set, the command must match both.
  - A rejected command is reported to Crafter and the order goes to review; if the same command arrives again it is rejected again.
- Commands run with console permissions on the main thread (on Folia, the global region scheduler).
- **Bedrock (Geyser/Floodgate):** If Floodgate is installed, its prefix is read from it and reported to Crafter.

### 6. Connection (protocol 3)

- The plugin keeps one WebSocket open to Crafter (`wss://api.crafter.net.tr/website/plugin/wss?protocol=3`). The
  server token is sent only in the `Authorization` header; logs show at most its first 8 characters (`cct_Ab12`).
- **Two-way:** Crafter pushes delivery commands the moment an order is paid and can ask the server whether a player is
  online, for the online player list and for the server status (players, version, TPS, uptime). With
  `console.enabled: true` the store owner can also run console commands from the dashboard and see their output.
- **Online-only:** joins, quits and a full player list after every connect tell Crafter who is online; commands for
  offline players wait at Crafter and are pushed when the player joins.
- **Acknowledgements** are batched, written to `data/commands.json` and removed only after Crafter confirms them. After
  a disconnect they are resent first, so a command never runs twice.
- **Reconnects** use a jittered backoff (1 s doubling up to 60 s) and the rules of each close code. A revoked token
  stops the plugin until `/crafter connect` runs again. If another server uses the same token, a warning is logged.
- **HTTP fallback:** if the WebSocket cannot be opened 3 times in a row (for example a proxy or firewall without
  WebSocket support), the plugin long-polls Crafter over HTTPS and tries the WebSocket again every 5 minutes.
- **Older Crafter versions** that only speak protocol 2 are detected automatically; the plugin then uses protocol 2 and
  tries protocol 3 again every 30 minutes. `protocol: 2` forces protocol 2.
- `/crafter status` shows the current transport: WebSocket (protocol 3), HTTP long-poll or WebSocket (protocol 2).

---

## 🔨 Building

Always produce release jars with a clean build (so stale `target/` files do not get mixed in):

```bash
mvn -B clean package
```

Jars: `spigot/target/crafter-connect-spigot-<version>.jar`, `velocity/target/…`, `bungee/target/…`, `nukkit/target/…`, `pnx/target/…`
(do not use the `original-*.jar` files). GitHub Actions runs `mvn -B clean verify` (build and unit tests) on every push
and PR and attaches the jars to the run.

### Releasing

Releases are published by `.github/workflows/release.yml` when a version tag is pushed:

1. Bump the version in every `pom.xml` (and `@Plugin(version = …)` in `CrafterVelocityPlugin`), add a
   `## <version>` section to `CHANGELOG.md` and merge the PR into `main`.
2. Tag the merge commit on `main` and push the tag:

   ```bash
   git checkout main && git pull
   git tag -a v2.2.1 -m "CrafterConnect 2.2.1"
   git push origin v2.2.1
   ```

3. The workflow checks that the tag matches the Maven version and is on `main`, runs `mvn -B clean verify` and creates
   the GitHub release `v2.2.0` with the five jars and the `CHANGELOG.md` section as notes. The plugin's update check
   reads the latest GitHub release.

---

## 🏗️ Features

- **Real-time delivery:** Purchases reach the server instantly, without a page refresh.
- **Advanced GUI:** A dynamically laid out, categorized and polished store menu.
- **Chest system:** Items bought on the website are kept safely on the server; players claim them any time with `/crafter chest`.
- **100% localization:** All messages, button names and placeholder outputs can be edited in `lang/tr.yml` or `lang/en.yml`.

---

## 📊 PlaceholderAPI Integration

The plugin is fully integrated with PlaceholderAPI (PAPI), so you can use data from your website in other plugins such as scoreboards, tab lists or holograms.

### Available placeholders

| Placeholder                              | Description                       | Example output   |
| :--------------------------------------- | :-------------------------------- | :--------------- |
| `%crafterconnect_balance%`               | The player's current credit       | `150.00 Balance` |
| `%crafterconnect_role%`                  | The player's role on the website  | `VIP` or `Guest` |
| `%crafterconnect_user_id%`               | The player's unique ID            | `839f27e4-...`   |
| `%crafterconnect_total_users%`           | Total registered members          | `1,245`          |
| `%crafterconnect_last_purchase_user%`    | Last buyer                        | `efesoroglu`     |
| `%crafterconnect_last_purchase_product%` | Name of the last purchased item   | `VIP+ Package`   |
| `%crafterconnect_top_loader_user%`       | Player who topped up the most     | `Steve123`       |
| `%crafterconnect_top_loader_amount%`     | Largest top-up amount             | `500.00`         |

> [!TIP]
> The balance format and default texts (such as the guest role name) are fully customizable in the language files (`lang/tr.yml`, `lang/en.yml`).

### How to use

1. Make sure **PlaceholderAPI** is installed on your server.
2. CrafterConnect registers itself with PAPI automatically when it loads.
3. Use the placeholders above in any compatible plugin (e.g. DeluxeMenus, TAB, FeatherBoard).

---

## 🛠️ Technical Design

- **Asynchronous architecture:** All network work runs without burdening the main server thread (no TPS impact).
- **Two-way communication:** WebSocket protocol 3 carries pushes, acknowledgements, events and requests in both directions; HTTP long-poll and protocol 2 are automatic fallbacks.
- **Maven modules:** `core` (shared logic), `spigot` (in-game UI), `velocity` and `bungee` (proxy support), `nukkit` (Cloudburst Nukkit 1.x) and `pnx` (PowerNukkitX 3.x).

**Build command:**

```bash
mvn -B clean verify
```

---

## 📜 License

This project is licensed under the **MIT License**. See the `LICENSE` file for details.
