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
| `/stadium accept <n>` | Reviewer: accept a stadium (same as `approve`); games on it are then played on fresh copies in the Stadium World |
| `/stadium visit <n>` | Go to a stadium, wherever it is |
| `/stadium world` | Reviewer/admin: go to the Stadium World |
| `/challenge` | Start a challenge |
| `/leaderboard` | All-time leaderboards: quickest goal, matches won, goals scored, time played |


Additional commands support player invitations and stadium goal configuration.

## Stadium World

A void world (`stadium-world.name`, default `stadium_world`) where stadiums of every type (football, Slam, One-Bounce, Color Cover, Hot Potato) exist only while they are being played on.

- Mark the area to copy with `stadiumpos1` and `stadiumpos2`. Your build stays where it is and is the template.
- When a game, test match or training starts, a copy of the box (blocks, tile entities, armor stands, item frames, displays) is generated in a free place in the Stadium World, and the game starts once it is ready.
- Several games can be played on the same stadium at once, each on its own copy. Use `/match watch <stadium>#2` to watch the second one.
- The copy is deleted 10 seconds after the game ends. Anyone still in it is sent back to where they were.
- A stadium with no usable area (made before areas existed) is played where it was built, one game at a time.
- Copies left over from a restart or crash are wiped at the next start (`plugins/<plugin>/stadium-instances.yml`).
- Upgrading: the permanent copies made by earlier versions are deleted at the first start and the stadiums point back at their builds. Back up the Stadium World first if you edited anything inside it.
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
