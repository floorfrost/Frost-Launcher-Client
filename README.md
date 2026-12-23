# Frost Launcher Client

> **Modified GPL-3.0 Fork Notice:** Frost Launcher Client is a customized open-source derivative of [PolyPlus](https://github.com/Polyfrost/PolyPlus) (Copyright (C) Polyfrost), modified on **2026-12-23** by **Frost Launcher** (`floorfrost`). This project is licensed under the **GNU General Public License v3.0** — see [LICENSE.md](LICENSE.md) and [NOTICE.md](NOTICE.md).

Frost Launcher Client is the in-game companion mod for **Frost Launcher**.

### Key Features

- **Lobby & Classic Menu:** Live 3D world-scene lobby, Quickplay recents, multiplayer, singleplayer, replays, and Frost Classic menu option.
- **Wardrobe (Skins & Capes):** Change Minecraft & Frost skins and static or animated GIF capes in-game, synced with Frost Launcher Firebase (`frost-lancher`) and Mojang profiles.
- **Social:** Friends, friend requests, friend codes, online status, direct messages, and group chats connected to Frost Launcher Firebase (`frost-lancher`).
- **Minecraft News:** Official Minecraft Java Edition news from Mojang (`launchercontent.mojang.com/v2/news.json`) directly in the lobby News tab.
- **Custom Pause Screen & Settings:** Unified OneConfig-integrated settings, HUD watermark, and customizable pause menu.

### Building

Requires JDK 21+ (built and verified with JDK 25):

```bash
./gradlew :26.4-fabric:build
```

Built jars are placed under `versions/<mc-version>-<loader>/build/libs/`.
