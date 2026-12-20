package com.oniimediaworks.hearthgrid;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;

/** Admin-authored sparse snapshots; no world edits occur during capture or publication. */
public final class TemplateService {
    private static final int SURFACE = TemplateGeometry.SURFACE, MAX_BOX = 262_144, MAX_BLOCKS = 16_384;
    private static final long MAX_NBT = 16 * 1024 * 1024;
    private static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static final Set<String> SAFE_BLOCK_ENTITIES = Set.of(
            "minecraft:barrel", "minecraft:chest", "minecraft:trapped_chest", "minecraft:furnace",
            "minecraft:smoker", "minecraft:blast_furnace", "minecraft:bed", "minecraft:banner",
            "minecraft:flower_pot", "minecraft:decorated_pot", "minecraft:sign", "minecraft:hanging_sign");
    private TemplateService() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("hearthgrid").then(Commands.literal("template")
                .requires(s -> s.hasPermission(2))
                .then(Commands.literal("status").executes(ctx -> status(ctx.getSource())))
                .then(Commands.literal("capture").then(Commands.argument("from", BlockPosArgument.blockPos())
                        .then(Commands.argument("to", BlockPosArgument.blockPos())
                                .then(Commands.argument("front-depth", IntegerArgumentType.integer(1, 128))
                                        .executes(TemplateService::capture)))))));
    }

    private static int status(CommandSourceStack source) {
        try {
            var current = root(source.getLevel()).resolve("current.nbt");
            String value = Files.exists(current) ? readVersion(read(current)).toString() : "none";
            source.sendSuccess(() -> Component.literal("Published Hearthgrid template: " + value), false);
            return 1;
        } catch (IOException | IllegalArgumentException e) {
            source.sendFailure(Component.literal("Cannot read Hearthgrid template: " + e.getMessage()));
            return 0;
        }
    }

    private static int capture(CommandContext<CommandSourceStack> ctx) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        var source = ctx.getSource();
        var level = source.getLevel();
        BlockPos a = BlockPosArgument.getLoadedBlockPos(ctx, "from");
        BlockPos b = BlockPosArgument.getLoadedBlockPos(ctx, "to");
        int x0 = Math.min(a.getX(), b.getX()), y0 = Math.min(a.getY(), b.getY()), z0 = Math.min(a.getZ(), b.getZ());
        int x1 = Math.max(a.getX(), b.getX()), y1 = Math.max(a.getY(), b.getY()), z1 = Math.max(a.getZ(), b.getZ());
        int depth = IntegerArgumentType.getInteger(ctx, "front-depth");
        int sx = x1 - x0 + 1, sy = y1 - y0 + 1, sz = z1 - z0 + 1;
        if (sx > 128 || sy > 64 || depth + sz - 1 > 128 || (long)sx * sy * sz > MAX_BOX
                || y0 < level.getMinBuildHeight() || y1 >= level.getMaxBuildHeight()) {
            source.sendFailure(Component.literal("Selection exceeds the plot bounds (128×128, height up to 64) or the volume limit."));
            return 0;
        }
        for (int cx = x0 >> 4; cx <= x1 >> 4; cx++) for (int cz = z0 >> 4; cz <= z1 >> 4; cz++) {
            if (!level.hasChunk(cx, cz)) {
                source.sendFailure(Component.literal("Load all staging chunks before capture."));
                return 0;
            }
        }
        try {
            var entries = new ListTag();
            var occupiedChunks = new ArrayList<Set<Long>>(6);
            for (int i = 0; i < 6; ++i) occupiedChunks.add(new HashSet<>());
            int center = (sx - 1) / 2;
            for (var pos : BlockPos.betweenClosed(x0, y0, z0, x1, y1, z1)) {
                BlockState state = level.getBlockState(pos);
                if (state.isAir() || pos.getY() == y0 && state.is(Blocks.GRASS_BLOCK)) continue;
                int relativeX = pos.getX() - x0 - center;
                int relativeY = pos.getY() - y0;
                int relativeDepth = pos.getZ() - z0 + depth;
                if (!TemplateGeometry.payloadDepth(relativeDepth))
                    throw new IllegalArgumentException("Build intersects the reserved gate/portal depth (usable 6–118) at " + pos.toShortString());
                for (int i = 0; i < 6; ++i) {
                    var point = TemplateGeometry.destination(new Layout.Address(0, 0, (char) ('a' + i)),
                            relativeX, relativeY, relativeDepth);
                    var chunks = occupiedChunks.get(i);
                    chunks.add(net.minecraft.world.level.ChunkPos.asLong(point.x() >> 4, point.z() >> 4));
                    if (chunks.size() > 32) throw new IllegalArgumentException("Template touches more than 32 chunks in at least one orientation.");
                }
                rejectUnsafe(state);
                if (entries.size() >= MAX_BLOCKS) throw new IllegalArgumentException("Template exceeds " + MAX_BLOCKS + " blocks.");
                var entry = new CompoundTag();
                entry.putInt("x", relativeX);
                entry.putInt("y", relativeY);
                entry.putInt("z", relativeDepth);
                entry.put("state", NbtUtils.writeBlockState(state));
                if (state.hasBlockEntity()) {
                    var entity = level.getBlockEntity(pos);
                    if (entity == null) throw new IllegalArgumentException("Missing block entity at " + pos.toShortString());
                    var entityId = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType()).toString();
                    if (!SAFE_BLOCK_ENTITIES.contains(entityId))
                        throw new IllegalArgumentException("Unsupported template block entity " + entityId + " at " + pos.toShortString());
                    entry.putString("entity_type", entityId);
                    entry.put("entity", entity.saveWithoutMetadata(level.registryAccess()));
                }
                entries.add(entry);
            }
            if (entries.isEmpty()) throw new IllegalArgumentException("Template contains no blocks.");
            UUID version = UUID.randomUUID();
            var snapshot = versionTag(version);
            snapshot.put("entries", entries);
            var root = root(level);
            var file = root.resolve("versions").resolve(version + ".nbt");
            writeAtomic(file, snapshot);
            // Enforce the same NBT budget on capture outputs before advertising them.
            read(file);
            writeAtomic(root.resolve("current.nbt"), versionTag(version));
            source.sendSuccess(() -> Component.literal("Published Hearthgrid template " + version + " (" + entries.size() + " blocks). Existing plots are unchanged."), true);
            return 1;
        } catch (IOException | IllegalArgumentException e) {
            source.sendFailure(Component.literal("Template not published: " + e.getMessage()));
            return 0;
        }
    }

    /**
     * Use only before committing/granting a NEW claim; deny all player/mod edits until it completes.
     * Pending markers pin the old revision through restart, even if an admin publishes a newer template meanwhile.
     * Never call during relocation or for existing/previously owned plots.
     */
    public static void ensurePlaced(ServerLevel home, Layout.Address address) {
        if (!home.getServer().isSameThread()) throw new IllegalStateException("Template placement must run on the server thread.");
        if (!home.dimension().location().toString().equals("hearthgrid:home")
                || !(home.getChunkSource().getGenerator() instanceof NeighborhoodGenerator))
            throw new IllegalStateException("Template placement requires the Hearthgrid dimension.");
        var root = root(home);
        var markerPath = root.resolve("plots").resolve(address.x() + "_" + address.y() + "_" + address.plot() + ".nbt");
        try {
            boolean isResume = Files.exists(markerPath);
            CompoundTag marker = isResume ? read(markerPath) : read(root.resolve("current.nbt"));
            UUID pinned = readVersion(marker);
            if (isResume && marker.getBoolean("complete")) return;
            var snapshot = read(root.resolve("versions").resolve(pinned + ".nbt"));
            if (!readVersion(snapshot).equals(pinned)) throw new IOException("Mismatched template version.");
            var entries = decode(home, address, snapshot);
            // Uniquely pin only once preflight succeeds; no world writes have happened yet.
            if (!isResume) {
                for (var e : entries) {
                    BlockState current = home.getBlockState(e.pos());
                    boolean virgin = e.pos().getY() == SURFACE ? current.is(Blocks.GRASS_BLOCK) : current.isAir();
                    if (!virgin) throw new IOException("Reserved plot is not fresh at " + e.pos().toShortString());
                }
                writeAtomic(markerPath, versionTag(pinned));
            }
            // Replay is idempotent while the unfinished plot remains unavailable to players.
            for (var e : entries) home.setBlock(e.pos(), e.state(), FLAGS);
            for (var e : entries) {
                if (!home.getBlockState(e.pos()).equals(e.state())) throw new IOException("Cannot stamp " + e.pos().toShortString());
                if (e.entity() != null) {
                    var entity = home.getBlockEntity(e.pos());
                    if (entity == null || !e.entityType().equals(BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType()).toString()))
                        throw new IOException("Block entity type mismatch at " + e.pos().toShortString());
                    entity.loadWithComponents(e.entity().copy(), home.registryAccess());
                    entity.setChanged();
                }
            }
            // Force a save before marking completion/allowing the claim. If this fails, keep PENDING.
            home.save(null, true, false);
            var done = versionTag(pinned);
            done.putBoolean("complete", true);
            writeAtomic(markerPath, done);
        } catch (IOException | IllegalArgumentException | ArithmeticException e) {
            throw new IllegalStateException("Unable to initialize Hearthgrid plot " + address + ": " + e.getMessage(), e);
        }
    }

    /**
     * Called only under the exclusive reservation of this vacant address. Verify the entire
     * transferable interior, including block entities, rather than trusting its claim or seed marker.
     * A never-stamped virgin plot can be prepared from the current template before transfer snapshots.
     */
    public static boolean vacancyMatchesActiveTemplate(ServerLevel home, Layout.Address address) {
        if (!home.getServer().isSameThread() || !home.dimension().location().toString().equals("hearthgrid:home")
                || !(home.getChunkSource().getGenerator() instanceof NeighborhoodGenerator)
                || home.getMinBuildHeight() != -64) return false;
        try {
            var root = root(home);
            var markerPath = root.resolve("plots").resolve(address.x() + "_" + address.y() + "_" + address.plot() + ".nbt");
            boolean hasMarker = Files.exists(markerPath);
            if (hasMarker && !read(markerPath).getBoolean("complete")) return false;
            UUID active = readVersion(read(root.resolve("current.nbt")));
            var snapshot = read(root.resolve("versions").resolve(active + ".nbt"));
            if (!readVersion(snapshot).equals(active)) return false;
            var expected = new HashMap<BlockPos, Entry>();
            var occupied = new HashSet<Section>();
            for (Entry e : decode(home, address, snapshot)) {
                expected.put(e.pos(), e);
                occupied.add(new Section(e.pos().getX() >> 4, e.pos().getY() >> 4, e.pos().getZ() >> 4));
            }
            int x0 = Math.addExact(address.centerX(), -63), x1 = Math.addExact(address.centerX(), 64);
            int front = address.frontZ(), direction = address.south() ? -1 : 1;
            int frontInner = Math.addExact(front, direction * 6), rearInner = Math.addExact(front, direction * 118);
            int z0 = Math.min(frontInner, rearInner), z1 = Math.max(frontInner, rearInner);
            var pos = new BlockPos.MutableBlockPos();
            boolean matchesActive = true, virgin = !hasMarker;
            var dirt = Blocks.DIRT.defaultBlockState();
            var grass = Blocks.GRASS_BLOCK.defaultBlockState();
            var air = Blocks.AIR.defaultBlockState();
            for (int cx = x0 >> 4; cx <= x1 >> 4; cx++) for (int cz = z0 >> 4; cz <= z1 >> 4; cz++) {
                if (!home.getWorldBorder().isWithinBounds(new net.minecraft.world.level.ChunkPos(cx, cz))) return false;
                var chunk = home.getChunk(cx, cz);
                for (int sy = -4; sy <= (home.getMaxBuildHeight() - 1) >> 4; sy++) {
                    var section = chunk.getSection(chunk.getSectionIndexFromSectionY(sy));
                    int baseY = sy << 4;
                    if (!occupied.contains(new Section(cx, sy, cz))) {
                        if (baseY > SURFACE && section.hasOnlyAir() && !section.maybeHas(s -> s != air)) continue;
                        if (baseY >= -48 && baseY + 15 < SURFACE && !section.maybeHas(s -> s != dirt)) continue;
                    }
                    int firstX = Math.max(x0, cx << 4), lastX = Math.min(x1, (cx << 4) + 15);
                    int firstZ = Math.max(z0, cz << 4), lastZ = Math.min(z1, (cz << 4) + 15);
                    for (int y = Math.max(-63, baseY); y <= Math.min(home.getMaxBuildHeight() - 1, baseY + 15); y++) {
                        BlockState baseline = y < SURFACE ? dirt : y == SURFACE ? grass : air;
                        for (int z = firstZ; z <= lastZ; z++) for (int x = firstX; x <= lastX; x++) {
                            BlockState state = section.getBlockState(x & 15, y & 15, z & 15);
                            var entry = expected.get(pos.set(x, y, z));
                            if (state != baseline || state.hasBlockEntity()) virgin = false;
                            if (matchesActive) {
                                if (state != (entry == null ? baseline : entry.state())) matchesActive = false;
                                else if (state.hasBlockEntity()) {
                                    var be = home.getBlockEntity(pos);
                                    matchesActive = entry != null && entry.entity() != null && be != null
                                            && entry.entityType().equals(BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType()).toString())
                                            && entry.entity().equals(be.saveWithoutMetadata(home.registryAccess()));
                                }
                            }
                            if (!matchesActive && !virgin) return false;
                        }
                    }
                }
            }
            if (matchesActive) return true;
            if (!virgin) return false;
            ensurePlaced(home, address);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private record Section(int x, int y, int z) {}

    private record Entry(BlockPos pos, BlockState state, String entityType, CompoundTag entity) {}

    private static List<Entry> decode(ServerLevel home, Layout.Address address, CompoundTag snapshot) throws IOException {
        var raw = snapshot.getList("entries", Tag.TAG_COMPOUND);
        if (raw.isEmpty() || raw.size() > MAX_BLOCKS) throw new IOException("Invalid template size.");
        var lookup = home.registryAccess().lookupOrThrow(Registries.BLOCK);
        var result = new ArrayList<Entry>(raw.size());
        var visited = new HashSet<BlockPos>();
        var chunks = new HashSet<Long>();
        for (int i = 0; i < raw.size(); i++) {
            var tag = raw.getCompound(i);
            int x = tag.getInt("x"), y = tag.getInt("y"), depth = tag.getInt("z");
            var point = TemplateGeometry.destination(address, x, y, depth);
            var pos = new BlockPos(point.x(), point.y(), point.z());
            var cell = Layout.cell(pos.getX(), pos.getZ());
            if (!cell.inPlots() || cell.fixtureWall() || !cell.address().equals(address) || !home.isInWorldBounds(pos)
                    || !home.getWorldBorder().isWithinBounds(pos) || !visited.add(pos)) throw new IOException("Illegal template position: " + pos);
            var original = tag.getCompound("state");
            BlockState state = NbtUtils.readBlockState(lookup, original);
            if (state.isAir() || !NbtUtils.writeBlockState(state).equals(original))
                throw new IOException("Missing or changed template block: " + original.getString("Name"));
            rejectUnsafe(state);
            String type = tag.getString("entity_type");
            CompoundTag payload = tag.contains("entity", Tag.TAG_COMPOUND) ? tag.getCompound("entity") : null;
            if ((payload != null) != state.hasBlockEntity() || (payload != null && !SAFE_BLOCK_ENTITIES.contains(type)))
                throw new IOException("Unsupported block entity data at " + pos);
            var applied = address.south() ? state.mirror(Mirror.LEFT_RIGHT) : state;
            result.add(new Entry(pos, applied, type, payload));
            chunks.add(net.minecraft.world.level.ChunkPos.asLong(pos));
        }
        // Load each affected chunk before the first write. Limit synchronous work per claim.
        if (chunks.size() > 32) throw new IOException("Template touches more than 32 chunks. Use a smaller starter build.");
        for (long chunk : chunks) home.getChunk(net.minecraft.world.level.ChunkPos.getX(chunk), net.minecraft.world.level.ChunkPos.getZ(chunk));
        return result;
    }

    private static void rejectUnsafe(BlockState state) {
        if (state.is(Blocks.COMMAND_BLOCK) || state.is(Blocks.CHAIN_COMMAND_BLOCK)
                || state.is(Blocks.REPEATING_COMMAND_BLOCK) || state.is(Blocks.STRUCTURE_BLOCK)
                || state.is(Blocks.JIGSAW) || state.is(Blocks.BARRIER) || state.is(Blocks.BEDROCK)
                || state.is(Blocks.END_PORTAL) || state.is(Blocks.END_GATEWAY) || state.is(Blocks.NETHER_PORTAL)
                || state.is(Blocks.MOVING_PISTON)) throw new IllegalArgumentException("Unsupported template block " + state.getBlock());
    }

    private static CompoundTag versionTag(UUID version) {
        var tag = new CompoundTag();
        tag.putInt("format", 1);
        tag.putUUID("version", version);
        return tag;
    }

    private static UUID readVersion(CompoundTag tag) throws IOException {
        if (tag.getInt("format") != 1 || !tag.hasUUID("version")) throw new IOException("Invalid template metadata.");
        return tag.getUUID("version");
    }

    private static Path root(ServerLevel level) {
        return level.getServer().getWorldPath(LevelResource.ROOT).resolve("hearthgrid-templates");
    }

    private static CompoundTag read(Path path) throws IOException {
        if (!Files.isRegularFile(path)) throw new IOException("No published template or missing data: " + path.getFileName());
        return NbtIo.readCompressed(path, NbtAccounter.create(MAX_NBT));
    }

    private static void writeAtomic(Path path, CompoundTag data) throws IOException {
        Files.createDirectories(path.getParent());
        Path temporary = Files.createTempFile(path.getParent(), ".pending-", ".nbt");
        try {
            NbtIo.writeCompressed(data, temporary);
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            try (var directory = FileChannel.open(path.getParent(), StandardOpenOption.READ)) { directory.force(true); }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
