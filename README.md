# Hearthgrid: custom chunk generator
Minecraft 1.21.1 / NeoForge 21.1.268 / Java 21 / ProjectE. Install only into a disposable pack after designated CI qualification; both client and server need it. This is not an upgrade of the two-plot preview and does not alter Overworld spawn.

The separate dimension is `hearthgrid:home`. Chunk (0,0) is a four-way intersection. Road centers repeat every 400×288 blocks (25×18 chunks); there are eight pavement blocks across each road. Each city block has six 130×130 outer / 128×128 inner plots, shared side walls, mirrored houses, front and rear doors, and an 18-block grass courtyard walled at its ends. Doors face the roads or enclosed courtyard. Houses receive the actual ProjectE table. Portal frames sit near the rear of each plot, paired across the courtyard. These are clearly separated from production travel logic; they are not active portals in this generator candidate.

Addresses are `x,y,letter`: x increases east, y increases south (Minecraft Z, **not** elevation). North row is a/b/c west to east, south is d/e/f west to east. Examples: `0,0,a`, `-1,0,f`. Signs are deterministic, waxed, and physically generated at the front gates. Geometry comes from the coordinates alone, so chunks can be generated out of order, and reloading existing chunks does not overwrite builds.

This module generates the terrain and fixtures; it does **not** grant claims, secure doors, enable portal travel, assign UUIDs to houses, or implement KeepInventory/self-rescue. Do not deploy it for public play until those systems have been integrated and tested. The vanilla spruce doors in this candidate are geometric placeholders. The physical glass is unmineable and piston-immovable in ordinary Survival; tests for modded placement/destruction and visitor access belong to the access layer.

## Qualification
Run the manual designated CI workflow for the exact revision, then smoke-test the artifact in a fresh isolated server/save with ProjectE. No old chunks should be reused. Use server console:
```
execute in hearthgrid:home run forceload add 8 8
execute in hearthgrid:home if block 8 36 8 minecraft:polished_andesite
execute in hearthgrid:home run forceload add 78 51
execute in hearthgrid:home if block 78 38 51 projecte:transmutation_table
execute in hearthgrid:home run forceload add 78 136
execute in hearthgrid:home if block 78 36 136 minecraft:lapis_block
execute in hearthgrid:home run forceload add 78 167
execute in hearthgrid:home if block 78 36 167 minecraft:lapis_block
execute in hearthgrid:home run forceload add -322 12
execute in hearthgrid:home run data get block -320 37 12 front_text
execute in hearthgrid:home run forceload remove all
```
Check generation and addresses on both sides of the origin, look at the glass and paired doors with a client, then restart and verify a changed test block persists. For multiplayer release also validate two stable claims after restart, visitors and courtyard residents with non-op accounts, portal travel to the actual city, and dimension-local self-rescue with no item duplication.
