<p align="center">
  <a href="https://modrinth.com/plugin/peyajcustomdisc">
    <img src="assets/readme-banner.png" alt="peyajCustomDisc — Custom music discs for Paper, Fabric, and NeoForge" width="100%" />
  </a>
</p>

<p align="center">
  <a href="https://modrinth.com/plugin/peyajcustomdisc"><img src="https://img.shields.io/modrinth/dt/peyajcustomdisc?label=Modrinth&color=ffadb8&style=flat-square" alt="Modrinth Downloads" /></a>
  <a href="https://bstats.org/plugin/bukkit/peyajCustomDisc/32671"><img src="https://img.shields.io/bstats/servers/32671?label=Servers&color=1f1f27&style=flat-square" alt="bStats Servers" /></a>
  <a href="https://bstats.org/plugin/bukkit/peyajCustomDisc/32671"><img src="https://img.shields.io/bstats/players/32671?label=Players&color=1f1f27&style=flat-square" alt="bStats Players" /></a>
</p>

<details>
<summary><strong>Requirements &amp; Platforms</strong></summary>

<br />

| Platform / Dependency | Supported Versions / Notes |
|---|---|
| Paper / Purpur | 1.21.x - 26.4 |
| Fabric | 1.21.x and 26.x (up to 26.4) |
| NeoForge | 1.21.1 and 26.x (coming soon) |
| Java | Java 21+ (Java 25 for Minecraft 26.x) |
| FFmpeg | Bundled inside the JAR for automatic audio conversion |
| WorldGuard | Optional (Paper) — enables region music and playlists |
| Geyser | Optional — Bedrock custom discs, textures, and holograms |

</details>

<details>
<summary><strong>Commands &amp; Permissions</strong></summary>

<br />

### Commands

| Command | Description |
|---|---|
| `/disc web` | Generate a one-time admin login link to the Web Studio |
| `/disc add <id> <url> <name> <author> [style]` | Download, convert, and add a custom disc (use underscores for spaces) |
| `/disc delete <id>` | Delete a custom disc and its files |
| `/disc give <player> <id>` | Give a custom disc to a player |
| `/disc list` | List all loaded discs |
| `/disc play <id>` | Play a disc directly (portable) |
| `/disc stop` | Stop custom disc music |
| `/disc catalog` | Open the in-game disc catalog GUI (Paper) |
| `/disc reload` | Reload config and custom discs |
| `/disc checkupdate` | Check Modrinth for a newer release |
| `/disc region set <region> <disc> [loop] [stereo]` | Assign a disc to a WorldGuard region (Paper) |
| `/disc region add <region> <disc>` | Add another disc to a WorldGuard region playlist (Paper) |
| `/disc region loop <region> [on\|off]` | Toggle or set looping for a region (Paper) |
| `/disc region stereo <region> [on\|off]` | Toggle or set stereo audio for a region (Paper) |
| `/disc region shuffle <region> [on\|off]` | Toggle or set playlist shuffle for a region (Paper) |
| `/disc region remove <region>` | Remove music from a WorldGuard region (Paper) |
| `/disc region list` | List configured WorldGuard region mappings (Paper) |

### Adding Discs

The recommended way to add discs is through the **Web Studio** (`/disc web`). Upload MP3, WAV, FLAC, M4A, MP4, WMA, AAC, WebM, or OGG files, paint a 16x16 disc texture, and save — conversion and resource pack building run automatically.

You can also add discs directly in-game from a direct audio URL:

```text
/disc add rushe https://mywebsite.com/audio/rushe.mp3 Rush_E Sheet_Music_Boss relic
```

Use underscores (`_`) for spaces in the track name and author. The final `style` argument is optional.

### Permissions

| Permission | Description |
|---|---|
| `pjcustomdisc.admin` | Access to all `/disc` commands (Paper) |
| `jukeboxweb.admin` | Access to `/disc web` and `/disc give` (Paper) |
| Operator Level 2 | Default command permission on Fabric and NeoForge |

</details>

<details>
<summary><strong>Configuration &amp; Important Notes</strong></summary>

<br />

> [!IMPORTANT]
> **Configure `web-port` and `public-url` FIRST before creating or adding custom discs.**
> 1. Set **`web-port`** to an open/allocated port on your host (internal bind port for the web studio and resource pack server).
> 2. Set **`public-url`** to your server's public IP or domain and port. Resource pack download URLs are built from this value; adding discs before setting it sends players `localhost` URLs that will fail.

> [!WARNING]
> **Do NOT use your Minecraft server port (default `25565`) for `web-port`.**
> The web studio and pack server run as a separate HTTP service. Allocate a separate port (such as `8080` or `25566`) to avoid a `BindException` on startup.

> [!WARNING]
> **Geyser Users & Bedrock Textures**
> When `auto-reload-geyser: true` is enabled, `/geyser reload` runs automatically after disc changes. Geyser cannot hot-reload brand-new resource pack textures while running, so newly created discs may appear as Paper on Bedrock until a full server `/restart` (replacing audio for an existing disc does not require a restart).

```yaml
# config.yml (Paper)
web-port: 8080
public-url: "http://your-server-ip:8080"
haproxy-support: false

# Region music (managed via /disc region commands)
region-music:
  spawn: "my_disc_id"

# Jukebox settings
jukebox:
  volume: 1.0
  pitch: 1.0
  sound-category: "RECORDS"
  range: 64.0
  enable-particles: true
```

</details>

<details>
<summary><strong>Live Stats (bStats)</strong></summary>

<br />

<p align="center">
  <a href="https://bstats.org/plugin/bukkit/peyajCustomDisc/32671">
    <img src="https://bstats.org/signatures/bukkit/peyajCustomDisc.svg" alt="bStats Chart" />
  </a>
</p>

</details>
