# WF's BBFL Basics ⚽

A Minecraft plugin by **WarlyFarly** providing basic utilities and a football match system for the BBFL Minecraft server.

**Platform:** Paper 26.3  
**Internal name:** `WFs_BBFL_Basics`

## Features

- 📯 **Whistle:** Global announcements with titles and sound effects.
- ⚽ **Football matches:** Create matches, invite players, assign teams, and track scores.
- 🏟️ **Stadiums:** Create stadiums, configure goals, and detect goals automatically.
- 👕 **Team jerseys:** Team-coloured chestplates restored after matches.
- ⏱️ **Match timers:** Two five-minute halves with half-time breaks.
- 🔔 **Freeze countdowns:** Five-second freezes with titles, action bars, and note-block sounds.
- 🖥️ **Interactive GUIs:** Menus for match management, stadium selection, and player invitations.

## Commands

| Command | Description |
|---|---|
| `/whistle` | Obtain the whistle |
| `/match` | Open the match menu |
| `/match create` | Create a match (you choose Red, Blue or referee first) |
| `/match role <red/blue/referee>` | Choose what you are in your own match, before kick-off |
| `/match start` | Start a match |
| `/match stadium <name>` | Select a stadium |
| `/match goal` | Manually award a goal |
| `/match end` | End a match |
| `/match leave` | Leave a match |
| `/stadium create <name>` | Create a stadium |
| `/stadium delete <name>` | Delete a stadium |
| `/stadium list` | List stadiums |
| `/stadium info <name>` | View stadium information |
| `/stadium stadiumpos1` / `stadiumpos2 [n]` | Mark two opposite corners of the box to copy to the Stadium World (required) |
| `/stadium stadiumposfawe [n]` | Set both of those corners from your FAWE selection |
| `/stadium accept <n>` | Reviewer: accept a stadium (same as `approve`); it is moved to the Stadium World automatically |
| `/stadium move <n\|all>` | Reviewer/admin: copy an approved (e.g. pre-existing) stadium to the Stadium World |
| `/stadium visit <n>` | Go to a stadium, wherever it is |
| `/stadium world` | Reviewer/admin: go to the Stadium World |
| `/challenge` | Start a challenge |
| `/leaderboard` | All-time leaderboards: quickest goal, matches won, goals scored, time played |


Additional commands support player invitations and stadium goal configuration.

## Stadium World

A void world (`stadium-world.name`, default `stadium_world`) that every stadium of every type (football, Slam, One-Bounce,
Color Cover, Hot Potato) lives in once it is accepted.

- Owners must set `stadiumpos1` and `stadiumpos2` before a stadium can be confirmed, submitted or accepted. Every point of the stadium (goals, centre, spawns, positions, bounds) has to be inside that box. The minigame commands (`/slamstadium`, `/obstadium`, `/ccstadium`, `/hpstadium`) have the same `stadiumpos1`, `stadiumpos2`, `accept` and `move`.
- Accepting a stadium copies everything in the box (blocks, tile entities, armor stands, item frames, displays) to its own place in the Stadium World and shifts all its points there. Places never overlap, and each newly placed stadium is at least 33 chunks (528 blocks) from every other one (`stadium-world.gap` can raise this).
- Pre-existing stadiums: set the area (reviewers can do this for any stadium), then `move <name>` or `move all`.
- The copy runs a few milliseconds per tick, one stadium at a time. A stadium switches over only when no game is being played on it.
- Editing a moved stadium brings its points back to your original build; accepting it again replaces the copy.
- Blocks can't be changed in the Stadium World without `wfsbbfl.stadium.admin` (`stadium-world.protect`).

## Permissions

- **Operator:** Access to the whistle and bypass functionality.
- `group.builder`: Stadium management access for the LuckPerms builder group.
- `wfsbbrl.stadium`: Stadium management permission.

## Installation

1. Build the plugin using Gradle.
2. Place the generated JAR in your server's `plugins` folder.
3. Restart your Paper server.
4. Configure stadiums and start playing!

Build with:

```bash
gradle build
```


## Development Status

The plugin is being actively developed, and we hope to get new versions out ASAP. If you have any bugs or features you want, leave it in issues!

**Developer:** WarlyFarly  
**Server:** BBFL  
**Platform:** Paper 26.3
