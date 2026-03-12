# Waystones Xaero Compat

A small Forge compatibility mod for Minecraft 1.20.1.

When a Waystone is activated (including natural/generated waystones after activation), this mod syncs a same-name waypoint into Xaero's Minimap waypoint data.

## Features

- Sync activated Waystones to Xaero Minimap waypoints.
- Uses runtime reflection only; does not copy code from third-party compatibility addons.
- Avoids duplicate waypoint creation by checking existing name+position in target world.

## Runtime Requirements

- Minecraft `1.20.1`
- Forge `47.4+`
- Waystones `14.1+` (recommended)
- Xaero's Minimap `25.3+` (recommended)
- Xaero's World Map `1.40+` (optional, client-side only)
- Balm `7.0+` (optional direct dependency; typically provided transitively by Waystones)

Notes:
- This mod can load without third-party mods, but integration only works when corresponding target mods are present.
- At least Waystones + Xaero's Minimap are recommended for full waypoint sync behavior.

## Build Dependencies

This project uses Cursemaven (no local jar dependency wiring):

- `curse.maven:waystones-245755:7682270`
- `curse.maven:xaeros-minimap-263420:7598586`
- `curse.maven:xaeros-world-map-317780:7598469`

## Build

```bash
./gradlew build
```

## License

This project is licensed under the MIT License. See `LICENSE`.

## Third-Party Compliance

- This project does not bundle or redistribute third-party mod jars.
- Integration targets in current setup:
	- Waystones (`waystones`)
	- Xaero's Minimap (`xaerominimap`)
	- Xaero's World Map (`xaeroworldmap`)
	- Minecraft Forge
- License and upstream reference details are documented in `NOTICE`.
