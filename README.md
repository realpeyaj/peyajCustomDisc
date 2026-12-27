<div align="center">
  <img src="https://raw.githubusercontent.com/realpeyaj/peyajCustomDisc/main/assets/logo.png" alt="peyajCustomDisc" width="72" />
  <br /><br />
  <a href="https://github.com/realpeyaj/peyajCustomDisc"><img src="https://tr7zw.github.io/uikit/social_buttons_icon/Github-Button-64.png" alt="GitHub" width="44" /></a>
  &nbsp;
  <a href="https://discord.gg/hZAaKgrHAW"><img src="https://tr7zw.github.io/uikit/social_buttons_icon/Discord-Button-64.png" alt="Discord" width="44" /></a>
  &nbsp;
  <a href="https://modrinth.com/plugin/peyajcustomdisc"><img src="https://tr7zw.github.io/uikit/social_buttons_icon/Modrinth-Button-64.png" alt="Modrinth" width="44" /></a>
  <br /><br />
  <p><strong>peyajCustomDisc</strong> is a lightweight custom music disc plugin and mod for Minecraft servers — upload any audio file, paint a 16x16 texture, and play it on Java and Bedrock with no client mod required.</p>
</div>

<table>
  <tr>
    <td width="50%" valign="top">
      <strong>Built-In Web Studio</strong><br />
      One-time <code>/disc web</code> browser login to upload tracks, preview tooltips, and paint 16x16 pixel disc art with up to 4x zoom.
    </td>
    <td width="50%" valign="top">
      <strong>Auto Audio &amp; Resource Packs</strong><br />
      Bundled FFmpeg converts MP3, WAV, FLAC, M4A, MP4, WMA, AAC &amp; WebM to OGG and builds non-destructive Java <code>.zip</code> and Bedrock <code>.mcpack</code> packs.
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <strong>Hoppers &amp; Redstone</strong><br />
      Automated hopper and dropper feeding, playback extraction protection, bottom-hopper ejection, and Shift-Right-Click loop mode.
    </td>
    <td width="50%" valign="top">
      <strong>Mob Dancing &amp; Crossplay</strong><br />
      Allays and Parrots dance to custom discs with zero vanilla audio overlap, plus full Geyser Bedrock audio, textures, and holograms.
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <strong>Regions &amp; In-Game Catalog</strong><br />
      WorldGuard region playlists with stereo transitions, <code>/disc catalog</code> GUI, and floating Now Playing holograms on Paper.
    </td>
    <td width="50%" valign="top">
      <strong>Multi-Loader Support</strong><br />
      Native builds for Paper / Purpur / Folia (<code>1.21–26.4.1</code>), Fabric (<code>1.21.1</code> &amp; <code>26.4.1</code>), and NeoForge (<code>1.21.1</code> &amp; <code>26.4.1</code>).
    </td>
  </tr>
</table>

<details>
<summary><strong>Quick Setup (Paper / Folia, Fabric &amp; NeoForge)</strong></summary>

<br />

**Paper / Purpur / Folia**
1. Place the Paper JAR in your `plugins/` folder and start the server once.
2. Open `plugins/peyajCustomDisc/config.yml` and set `web-port` to an open port **separate from `25565`** (e.g. `8080`) and `public-url` to your server's public IP or domain with that port (e.g. `http://your-server-ip:8080`) **before adding discs**.
3. Restart and run `/disc web` in-game to open the Disc Creator and upload your first track.

**Fabric / NeoForge**
1. Place the matching Fabric or NeoForge JAR (plus `fabric-language-kotlin` on Fabric or `Kotlin for Forge` on NeoForge) in your `mods/` folder and start the server once.
2. Open `config/peyajCustomDisc/config.json` and set `webPort` (separate from `25565`) and `publicUrl` **before adding discs**.
3. Restart and run `/disc web` in-game to upload tracks and give discs via `/disc give`.

*FFmpeg is bundled inside the JAR with zero extra setup. On Geyser servers, newly created discs require a full `/restart` once so Bedrock clients load the new item texture (replacing audio on an existing disc does not).*

</details>

<details>
<summary><strong>Commands</strong></summary>

<br />

| Command | Description | Access |
| :--- | :--- | :--- |
| `/disc web` | Generate a one-time Web Studio login link | Admin |
| `/disc give <player> <id>` | Give a custom music disc to a player | Admin |
| `/disc list` | List all loaded custom discs | Admin |
| `/disc play <id>` | Play a custom disc directly (portable) | Admin |
| `/disc stop` | Stop custom disc music | Admin |
| `/disc catalog` | Open the in-game disc catalog GUI (Paper) | Admin |
| `/disc add <id> <url> <name> <author> [style]` | Add a disc from a direct URL (use `_` for spaces) | Admin |
| `/disc delete <id>` | Delete a custom disc and its files | Admin |
| `/disc reload` | Reload configuration and custom discs | Admin |
| `/disc checkupdate` | Check Modrinth for a newer release (Paper) | Admin |
| `/disc region set <region> <disc> [loop] [stereo]` | Assign music to a WorldGuard region (Paper) | Admin |
| `/disc region add <region> <disc>` | Add a disc to a WorldGuard region playlist (Paper) | Admin |
| `/disc region <loop\|stereo\|shuffle> <region> [on\|off]` | Configure region playback options (Paper) | Admin |
| `/disc region <remove\|list>` | Remove or list WorldGuard region mappings (Paper) | Admin |

*Permissions: `pjcustomdisc.admin` (all commands) and `jukeboxweb.admin` (`/disc web` & `/disc give`) on Paper; Operator Level 2 on Fabric and NeoForge.*

</details>

<br />

<p align="center">
  <a href="https://modrinth.com/plugin/peyajcustomdisc"><img src="https://img.shields.io/modrinth/dt/peyajcustomdisc?style=for-the-badge&logo=modrinth&logoColor=white&label=Modrinth&color=815f97&labelColor=18141c" alt="Modrinth Downloads" /></a>
  &nbsp;
  <a href="https://bstats.org/plugin/bukkit/peyajCustomDisc/32671"><img src="https://img.shields.io/bstats/servers/32671?style=for-the-badge&label=Servers&color=815f97&labelColor=18141c" alt="bStats Servers" /></a>
  &nbsp;
  <a href="https://bstats.org/plugin/bukkit/peyajCustomDisc/32671"><img src="https://img.shields.io/bstats/players/32671?style=for-the-badge&label=Players&color=815f97&labelColor=18141c" alt="bStats Players" /></a>
</p>
