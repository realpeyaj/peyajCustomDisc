<div align="center">

<img src="https://raw.githubusercontent.com/realpeyaj/peyajCustomDisc/main/assets/logo.png" alt="peyajCustomDisc" width="64" />

# peyajCustomDisc

Custom music discs for Minecraft servers. Upload an audio file, paint a 16x16 texture, and play it on Java and Bedrock with no client mod required.

[![Modrinth](https://img.shields.io/modrinth/dt/peyajcustomdisc?style=flat-square&label=modrinth&labelColor=18181b&color=815f97)](https://modrinth.com/plugin/peyajcustomdisc)
[![Servers](https://img.shields.io/bstats/servers/32671?style=flat-square&label=servers&labelColor=18181b&color=27272a)](https://bstats.org/plugin/bukkit/peyajCustomDisc/32671)
[![Players](https://img.shields.io/bstats/players/32671?style=flat-square&label=players&labelColor=18181b&color=27272a)](https://bstats.org/plugin/bukkit/peyajCustomDisc/32671)
[![Loaders](https://img.shields.io/badge/loaders-Paper%20%7C%20Fabric%20%7C%20NeoForge*-27272a?style=flat-square&labelColor=18181b)](https://modrinth.com/plugin/peyajcustomdisc)
[![License](https://img.shields.io/badge/license-GPL--3.0-27272a?style=flat-square&labelColor=18181b)](https://www.gnu.org/licenses/gpl-3.0.en.html)

</div>

## Features

- **Web Studio (`/disc web`)** — One-time browser login to upload audio and paint 16x16 disc textures
- **Bundled FFmpeg** — Converts MP3, WAV, FLAC, M4A, MP4, WMA, AAC, and WebM to OGG automatically
- **Automatic Packs** — Builds non-destructive Java `.zip` and Bedrock `.mcpack` resource packs
- **Redstone & Hoppers** — Hopper/dropper auto-feeding, safe extraction after playback, and Shift-Right-Click looping
- **Mob Dancing** — Nearby Allays and Parrots dance to custom discs without overlapping vanilla audio
- **Region Music (Paper)** — Assign single tracks or shuffled playlists to WorldGuard regions
- **Catalog & Holograms (Paper)** — Browse discs in `/disc catalog` with Now Playing displays
- **Geyser Support** — Bedrock players hear custom audio and see custom textures and holograms

## Compatibility

| Target | Version |
|---|---|
| Paper / Purpur | `1.21.x` - `26.4` |
| Fabric | `1.21.x`, `26.x` (up to `26.4`) |
| NeoForge* | `1.21.1`, `26.x` (coming soon) |
| Java | `21+` (`25` for Minecraft `26.x`) |
| FFmpeg | Bundled |
| WorldGuard | Optional (Paper region playlists) |
| Geyser | Optional (Bedrock crossplay) |

## Quick Start

1. Drop the JAR into `plugins/` (Paper) or `mods/` (Fabric) and start the server once.
2. Set an open `web-port` (not `25565`) and your server's `public-url` in the config, then restart.
3. Run `/disc web` in-game, upload an audio file, and give yourself the disc with `/disc give` or `/disc catalog`.

## Commands

| Command | Description |
|---|---|
| `/disc web` | Generate a one-time Web Studio login link |
| `/disc give <player> <id>` | Give a custom disc to a player |
| `/disc list` | List all loaded discs |
| `/disc play <id>` | Play a disc directly (portable) |
| `/disc stop` | Stop custom disc music |
| `/disc catalog` | Open the in-game disc catalog (Paper) |
| `/disc add <id> <url> <name> <author> [style]` | Add a disc from a direct URL (use `_` for spaces) |
| `/disc delete <id>` | Delete a custom disc and its files |
| `/disc reload` | Reload config and discs |
| `/disc region set <region> <disc> [loop] [stereo]` | Set WorldGuard region music (Paper) |
| `/disc region add <region> <disc>` | Add a track to a region playlist (Paper) |
| `/disc region <loop\|stereo\|shuffle> <region> [on\|off]` | Configure region playback (Paper) |
| `/disc region remove <region>` | Remove region music (Paper) |
| `/disc region list` | List region mappings (Paper) |

```text
/disc add rushe https://mywebsite.com/audio/rushe.mp3 Rush_E Sheet_Music_Boss relic
```

## Permissions

| Node | Scope |
|---|---|
| `pjcustomdisc.admin` | All `/disc` commands (Paper) |
| `jukeboxweb.admin` | `/disc web` and `/disc give` (Paper) |
| `OP Level 2` | Default permission on Fabric and NeoForge |

## Configuration

> [!IMPORTANT]
> **Set `web-port` and `public-url` before adding discs.**
> `public-url` is used to build resource pack download links sent to players. Adding discs while it still points to `localhost` will cause pack downloads to fail.

> [!WARNING]
> **Do not use port `25565` for `web-port`.**
> The web studio and pack host run on their own HTTP port (e.g. `8080` or `25566`). Reusing your Minecraft port causes a `BindException`.

> [!WARNING]
> **Geyser Bedrock textures require a full restart on new discs.**
> Geyser cannot hot-reload brand-new item textures while running. New discs appear as Paper on Bedrock until a full `/restart` (replacing audio on an existing disc does not require a restart).

```yaml
# config.yml (Paper)
web-port: 8080
public-url: "http://your-server-ip:8080"
haproxy-support: false

region-music:
  spawn: "my_disc_id"

jukebox:
  volume: 1.0
  pitch: 1.0
  sound-category: "RECORDS"
  range: 64.0
  enable-particles: true
```

## Stats

<div align="center">

[![bStats](https://bstats.org/signatures/bukkit/peyajCustomDisc.svg)](https://bstats.org/plugin/bukkit/peyajCustomDisc/32671)

</div>
