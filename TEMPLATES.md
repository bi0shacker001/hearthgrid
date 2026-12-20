# Admin-authored starter plots
Admin capture and first placement are implemented. Existing prototype saves are not automatically migrated.

An admin builds a starter plot in a staging area and publishes an immutable, named template revision. The private plot can provide buildings, blocks already installed on the server, and supported block-entity data. ProjectE is an optional choice specific to The Worlds We Fled, not a plugin dependency. Any template that uses a missing block or unsupported data must fail validation before publication rather than silently substitute or discard it. There is no hard-coded starter house. Until an admin publishes a template, the generator supplies streets, plot fencing and portals but does not issue new player homes.

The template is an overlay inside the 128×128 private interior of the 130×130 outer plot. Hearthgrid itself owns public roads, doors, plot walls, courtyard walls, addresses and portal landing positions. Store a canonical road-facing orientation and an explicit anchor; rotate or mirror directional blocks and supported metadata for opposite rows. Default capture excludes entities, scheduled ticks and player state. Validate the selected volume, build-height bounds, protected clearances and chunk availability. Use chunk-sized sections so a template is not limited to vanilla structure-block dimensions.

Capture selects a surface-aligned region; the minimum selected Y becomes Y36, and the front-depth argument positions the near edge along the North-row home axis. The implementation caps height at 64 blocks, selected volume at 262,144 cells, authored entries at 16,384, and populated chunks at 32. The south row mirrors the depth axis. Pin a template revision before the first placement into a plot. Stamp that plot exactly once, before opening it to the player. Use a durable placement journal and verify every changed section; do not allow claims or edits while stamping. Publishing a new revision changes future first placements only. Reopening a world or loading an inhabited chunk never re-applies a template.

Relocation is separate from stamping. A vacant destination can be reset only as part of a validated transfer. Preserve the owner’s build and contents; shared courtyards always stay put. Require two signatures for swaps and journal both original private payloads before mutating either one. An unknown or non-relocatable modded block entity is a preflight error, not permission to drop contents. See RELOCATION.md for the fail-closed transaction boundary.

## Acceptance
1. Admin captures a recognizable house signed by that admin, then publishes template revision 1.
2. New plots on both sides of a courtyard get equivalent, correctly oriented street-facing builds and valid door clearance.
3. Publish a different template, restart, and generate another plot. The new lot gets the new template; both inhabited lots retain their edits.
4. A base NeoForge client without Hearthgrid joins successfully. Use a vanilla-only template for that case; a modded template still requires the ordinary mods on both ends.
5. Run the independent relocation request tests and prove real crash recovery separately before exposing transfer commands.
