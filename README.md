<p align="center"><img src="brand/icon.png" width="96" alt=""></p>

<h1 align="center">UnifiedMC Server</h1>

<p align="center">
Lets a Minecraft server hand out its own mods, over the port it is already listening on.
</p>

Drop it in `mods/`, restart, and any [UnifiedMC](https://github.com/EJTP/UnifiedMC) client
that pings the server knows which version, which loader and which jars it needs — and where
to get them. The server is the source of truth and the CDN: whatever sits in `mods/` is what
the client gets.

## Platforms

NeoForge today. Fabric, Paper and Spigot are meant to follow — the mod deliberately touches
no Minecraft class beyond the `@Mod` annotation, so a port is mostly a different entry point
and a different way to install the connection sniffer, not a rewrite. Not done yet.

## Install

```sh
sh build.sh                                   # needs a JDK 21 and curl
cp unifiedmc-server-0.1.0.jar /path/to/server/mods/
```

Restart. It creates its directories, writes `config/unifiedmc.properties` and logs what it
found:

```
[unifiedmc] 42 shared, 7 client-only, 118 config files, 3 datapacks, 1 resourcepacks, 2 shaders, 2 held back
[unifiedmc] publishing on the game port
```

If the publisher cannot start, it says so and the server carries on without it.

## Directories

```
mods/                            loaded here, and sent to clients
unifiedmc/client/                sent to clients, never loaded here
unifiedmc/client-config/         config that overrides config/, every launch
world/datapacks/                 the datapacks this world runs, sent to clients too
unifiedmc/client-datapacks/      datapacks for clients, overriding the world's by name
unifiedmc/client-resourcepacks/  sent to clients, into resourcepacks/
unifiedmc/client-shaders/        sent to clients, into shaderpacks/
unifiedmc/server-only.txt        one name per line: things clients must not get
```

`client/` is the point of the layout: a client-only mod in `mods/` is how a server dies on
startup, so shaders and minimaps live where the loader does not scan. `client-config/` is for
files that legitimately differ between the two sides. `server-only.txt` keeps things out of
the manifest — `config/` is readable by anyone who can reach the port, with no token asked for,
so a webhook url or an API token in there belongs on that list. A bare name matches a file; a
name ending in `/` holds back a whole directory and everything under it. Logs, backups and per-player state are held back
without being asked.

The world's datapacks go out because the client should have the same recipes and loot tables:
a recipe viewer then shows the truth, and a copy opened in singleplayer is the same world. They
are data, never code. A pack may be a zip or a directory — a directory holding `pack.mcmeta`
(or, for a shaderpack, `shaders/`) is zipped into `unifiedmc/cache/` and served as
`<name>.zip`, always with the same bytes, so a rescan does not make every client download it
again. A directory without that marker is skipped and said so in the log.

## What it serves

```
GET /unifiedmc.json        the manifest
GET /mods/<sha1>           one mod
GET /config/<sha1>         one config file
GET /datapacks/<sha1>      one datapack
GET /resourcepacks/<sha1>  one resource pack
GET /shaders/<sha1>        one shaderpack
```

```json
{
  "minecraft": "1.21.1",
  "loader": { "type": "neoforge", "version": "21.1.247" },
  "mods":          [{ "name": "sodium.jar", "sha1": "6a56…", "url": "/mods/6a56…" }],
  "config":        [{ "path": "create-common.toml", "sha1": "b12f…", "url": "/config/b12f…", "force": false }],
  "datapacks":     [{ "name": "Recipes Extra.zip", "sha1": "9d4e…", "url": "/datapacks/9d4e…" }],
  "resourcepacks": [{ "name": "Faithful.zip", "sha1": "5eec…", "url": "/resourcepacks/5eec…" }],
  "shaders":       [{ "name": "BSL.zip", "sha1": "1679…", "url": "/shaders/1679…" }]
}
```

Every url in the manifest is relative, so the client resolves it against whatever address it
reached the server on — behind a proxy or a port forward, nothing has to be configured.

HTTP is answered on the game port, in front of Minecraft's own decoders: hosting usually
hands out one port, and asking every player to type a second one makes this unusable. The two
protocols are told apart at the first four bytes and cannot be confused. Its own port
(`25566` by default) stays available as well.

## Settings

`config/unifiedmc.properties`:

| Property | Default | |
|---|---|---|
| `port` | `25566` | own HTTP port; `0` for the game port only |
| `share-game-port` | `true` | answer HTTP on the Minecraft port too |
| `loader` | `neoforge` | what clients should install |
| `loader-version` | detected | read from `libraries/net/neoforged/neoforge/` |
| `minecraft` | derived | NeoForge numbers itself after its Minecraft |
| `admin-token` | absent | 32+ characters enables `/admin/`; absent means off |

With a token set, the CLI in the client repository can add or remove a client mod and trigger
a rescan without SFTP. The rules are in
[docs/remote-control.md](https://github.com/EJTP/UnifiedMC/blob/master/docs/remote-control.md).

## Building

One `javac` call — the mod touches no Minecraft class beyond the `@Mod` annotation, so gradle
here would be ceremony. `build.sh` fetches Netty, FancyModLoader and Mixin into `.toolchain/`
for the compile only, then runs the self-check with assertions on and packs the jar. CI runs
exactly that script.

## Licence

MIT. See [LICENSE](LICENSE).

---

NOT AN OFFICIAL MINECRAFT PRODUCT. NOT APPROVED BY OR ASSOCIATED WITH MOJANG OR MICROSOFT.
