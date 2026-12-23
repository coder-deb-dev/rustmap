# Rust Minimap

A small minimap for plain Minecraft Java 26.3 on 64-bit Windows. No mod loader needed.
Map storage, drawing and waypoints are written in Rust; a small Java agent connects them to the game.

## Install

1. Download `rustmap.jar` from Releases and save it as `C:\rustmap\rustmap.jar` (not in `mods`).
2. In your launcher, add this to the start of the 26.3 installation's JVM arguments:

       -javaagent:C:\rustmap\rustmap.jar

3. Start the game and open a world.

To uninstall, remove that line.

## Keys

- **Z**: change zoom
- **B**: add a waypoint here, or remove one within 4 blocks

## Limits

Tested only in singleplayer on the plain game. No mob radar, cave maps or settings screen.
Some servers ban minimaps, so check the rules first.

## Build

Needs Rust (GNU toolchain), JDK 25 in `%USERPROFILE%\.jdks`, and Minecraft 26.3 installed. Run `build.ps1`.

Not affiliated with Mojang or Microsoft.
