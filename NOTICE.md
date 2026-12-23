# Frost Launcher Client — Third-Party & Modification Notice

This repository (`floorfrost/Frost-Launcher-Client`) is a modified derivative of
**PolyPlus** by **Polyfrost** (<https://github.com/Polyfrost/PolyPlus>),
licensed under the **GNU General Public License v3.0 (GPL-3.0)** (see [LICENSE.md](LICENSE.md)).

Per GNU General Public License v3.0 Section 5:

- **Original Copyright:** Copyright (C) Polyfrost and contributors. All original copyright notices in source files remain intact.
- **Modifications (2026-12-23 onwards):** Copyright (C) Frost Launcher (`floorfrost`).
  Prominent summary of changes made in this fork:
  - Rebranded UI chrome, logos, watermarks, window titles, and mod metadata to **Frost Launcher** (`Frost Launcher Client`).
  - Removed the Marketplace, Events, and Lobby Stats tabs/surfaces.
  - Switched the Lobby News feed from `polyfrost.org/rss.xml` to official Mojang Minecraft Java news (`https://launchercontent.mojang.com/v2/news.json`).
  - Connected Social (friends, friend requests, presence, groups/DMs via Firebase Auth + Realtime Database) and Wardrobe (skins & static/animated capes via Firestore + local customization) to Frost Launcher's Firebase backend (`frost-lancher`), while preserving local/Mojang cape & skin support.
  - Disabled upstream Polyfrost crash telemetry / Sentry uploads by default so crashes from this fork are not sent upstream.
- **License of Modified Work:** This work as a whole is licensed under the GNU General Public License, Version 3.0 (`LICENSE.md`).
  Nothing in this repository relicenses the separate Frost Launcher desktop application repository.
