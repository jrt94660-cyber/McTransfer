# McTransfer 1.1.19

Paper plugin for direct native server transfers (no proxy required), server selector GUI, cached destination status polling, PlaceholderAPI placeholders, and a customizable multiplayer server-list MOTD, including aggregate player counts through Paper's extended ping event.

## Requirements
- Paper 1.21.11+ (Java 21). Native Java dialogs are shown only to compatible 1.21.7+ Java clients. Older or unknown Java client versions and Bedrock players automatically receive the chest GUI.
- PlaceholderAPI is optional and only required for PlaceholderAPI placeholders.
- Geyser-Spigot or Geyser is optional and used for Bedrock player detection.

## Transfers
Use `/transfer <server-key>`. The configured destination keys are listed under `servers:`.

## Multiplayer server-list MOTD
McTransfer can replace the server-list MOTD shown in the Minecraft Multiplayer screen. Configure `server-list.motd.line1`, `line2`, and `line3` in `config.yml`. It supports legacy `&` colors, `<color:#RRGGBB>`, `<gradient:#RRGGBB:#RRGGBB>text</gradient>`, `<b>...</b>` or `<bold>...</bold>`, and ignores MiniMOTD shadow tags.

Per-server placeholders use the server key:
- `<server_economy_name>`
- `<server_economy_online>`
- `<server_economy_max>`
- `<server_economy_status>`

Global placeholders: `<online_players>` and `<max_players>`. Set `server-list.use-aggregate-player-count: true` to show the combined online count of configured, enabled destinations in the multiplayer player-count field. The displayed maximum is controlled by `server-list.max-players`.

Destination status is polled asynchronously and cached (30 seconds by default), so incoming server-list pings do not wait for remote servers. Configure Java ping addresses under each destination's `java.host` and `java.port`. The status line uses cached ping results; an unreachable destination displays 0 players and Offline.

## PlaceholderAPI
Format: `%mctransfer_<server-key>_players%`. Example: `%mctransfer_economy_players%`.

## Server selector
Players receive a glowing paper in hotbar slot 5. Right-click it to open the server selector GUI, then click an enabled destination to transfer. Up to five destination servers are supported.

## Commands
- `/transfer <server-key>`
- `/transfer reload` (permission `mctransfer.admin`)
