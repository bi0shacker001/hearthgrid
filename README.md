# Hearthgrid

Self-contained server-side NeoForge 21.1.268 module for Minecraft 1.21.1 / Java 21. No extra dependency on ProjectE. The server’s template may use blocks from mods both sides already have. Run the exact CI-built JAR on a **fresh test world** first; old prototype worlds are not migrated automatically.

## Set up a neighborhood

1. In a staging area, build a north-facing starter plot or house. Select the two corners around its surface and build. The minimum selected Y maps to the home-world surface at Y36. Leave the first five and last ten blocks of plot depth for Hearthgrid’s protected entrances and portal.
2. Run `/hearthgrid template capture <from> <to> <front-depth>` as an operator. An ordinary house can start at inward depth 30. Capture validates and publishes one version for future new homes; it never changes an occupied plot.
3. In the Overworld, run `/hearthgrid city <entry> <arrival>` with the two three-coordinate positions. Entry is the air block a player steps into; arrival is a separate, clear standing spot. This does not set world spawn: normal first join remains in the starter city.
4. Players step onto the city entry or run `/hearthgrid home` next to it. The first visit stamps one template and assigns a permanent address. Admins can use `/hearthgrid seed x,y,a` to pre-seed a vacant address without assigning ownership.
5. At home the rear frame returns to the city. `/hearthgrid permit <player>` grants interaction but not build rights. `/hearthgrid unpermit <player>` revokes access. All six local owners can build in their walled courtyard. Roads and fixed plot fixtures are kept separate.

Addresses are `x,y,a–f`; y is geographic Minecraft Z, not elevation. The north row is a/b/c, the south row d/e/f, both west to east. Roads are 8 wide, from a four-way intersection in chunk (0,0), recurring every 25×18 chunks. Plots are 130×130 outside, 128×128 inside. Each street-facing gap is one block, with two blocks at the short ends. The central courtyard is 18 blocks deep. Vanilla barriers provide physical full-height walls, with vanilla glass displays along the lower 32 visible blocks.

## Move and swap

- `/hearthgrid move x,y,a` requests a currently vacant, legal plot. Confirm the exact request with `/hearthgrid accept <request-id>`.
- `/hearthgrid swap <player>` sends an offer to that owner, who must accept it. Either side can cancel with `/hearthgrid cancel <request-id>`.
- Private builds and supported contents travel with owners. Shared courtyards, streets, address signs, and portal landing zones stay fixed. The source of a move becomes a vacant plot again. Unsupported live entities, mod-specific block data, and other unknown payloads are refused rather than discarded. See [relocation details](RELOCATION.md).
- The dimension pauses normal gameplay ticks while a transfer is fenced, but chunk loading and the rest of the server continue. The source and target remain protected until the journal verifies or restores the changes; do not manually delete a journal to unstick a transfer.

In Hearthgrid only, death uses KeepInventory and returns an assigned player to their home. Bare `/kill` is self-only for non-operators in this dimension; the normal target form still requires operator permission. `/hearthgrid rescue` can return to a clear landing pad without dying. NeoForge event protection is intended for ordinary gameplay; automated interactions from unrelated mods and third-party grave/accessory hooks need separate compatibility checks.

## Qualification

Run the manual GitHub Actions workflow on the exact develop SHA. The build runs layout, template geometry and relocation consent tests. Smoke-test the resulting JAR in disposable NeoForge with no other mods, and separately join from a normal client without Hearthgrid. Install only after real two-player checks: claim and restart, guest/build boundaries, courtyard edits, city travel, a move with a chest, mutually approved swap, and home death preserving items and XP without changing Overworld behavior. See [templates](TEMPLATES.md) and [transfer limitations](RELOCATION.md).
