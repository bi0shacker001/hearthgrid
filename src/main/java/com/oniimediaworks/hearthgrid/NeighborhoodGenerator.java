package com.oniimediaworks.hearthgrid;

import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.StandingSignBlock;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;

public final class NeighborhoodGenerator extends FlatLevelSource {
    public static final MapCodec<NeighborhoodGenerator> CODEC = RecordCodecBuilder.mapCodec(instance ->
        instance.group(FlatLevelGeneratorSettings.CODEC.fieldOf("settings").forGetter(NeighborhoodGenerator::settings))
            .apply(instance, NeighborhoodGenerator::new));
    private static final int SURFACE = 36;
    private static final ResourceLocation TABLE = ResourceLocation.fromNamespaceAndPath("projecte", "transmutation_table");
    public NeighborhoodGenerator(FlatLevelGeneratorSettings settings) { super(settings); }

    @Override protected MapCodec<? extends net.minecraft.world.level.chunk.ChunkGenerator> codec() { return CODEC; }

    @Override public CompletableFuture<ChunkAccess> fillFromNoise(
            Blender blender, RandomState random, StructureManager structures, ChunkAccess chunk) {
        return super.fillFromNoise(blender, random, structures, chunk).thenApply(this::generate);
    }

    private ChunkAccess generate(ChunkAccess chunk) {
        var p = new BlockPos.MutableBlockPos();
        for (int z = chunk.getPos().getMinBlockZ(); z <= chunk.getPos().getMaxBlockZ(); z++) {
            for (int x = chunk.getPos().getMinBlockX(); x <= chunk.getPos().getMaxBlockX(); x++) {
                var c = Layout.cell(x, z);
                if (Layout.pavement(x, z)) put(chunk, p, x, SURFACE, z, Blocks.POLISHED_ANDESITE);
                if (c.fixtureWall()) {
                    var barrier = Blocks.BARRIER.defaultBlockState();
                    for (int y = chunk.getMinBuildHeight() + 1; y < chunk.getMaxBuildHeight(); y++) {
                        if (!c.door() || (y != SURFACE + 1 && y != SURFACE + 2)) {
                            chunk.setBlockState(p.set(x, y, z), barrier, false);
                        }
                    }
                    if (c.door()) {
                        boolean front = c.inward() == 0;
                        Direction facing = (c.south() == front) ? Direction.SOUTH : Direction.NORTH;
                        door(chunk, p, x, SURFACE + 1, z, facing);
                    }
                } else if (c.inPlots()) {
                    plot(chunk, p, x, z, c);
                } else if (!Layout.pavement(x, z)) {
                    var north = Layout.cell(x, z + 1);
                    var south = Layout.cell(x, z - 1);
                    if (north.inPlots() && !north.south() && north.inward() == 0 && north.dx() == 2) {
                        sign(chunk, p, x, z, north);
                    } else if (south.inPlots() && south.south() && south.inward() == 0 && south.dx() == 2) {
                        sign(chunk, p, x, z, south);
                    }
                }
            }
        }
        if (chunk instanceof ProtoChunk proto) addWallVisuals(proto);
        return chunk;
    }

    // At most one stock display per contiguous wall segment in a chunk. Barriers are the actual wall.
    // Split runs at doors so the display never covers a doorway. Do not load or write neighboring chunks.
    private static void addWallVisuals(ProtoChunk chunk) {
        var pos = chunk.getPos();
        for (boolean alongZ : new boolean[]{true, false}) {
            int minFixed = alongZ ? pos.getMinBlockX() : pos.getMinBlockZ();
            int minVarying = alongZ ? pos.getMinBlockZ() : pos.getMinBlockX();
            for (int fixed = minFixed; fixed < minFixed + 16; fixed++) {
                for (int start = minVarying; start < minVarying + 16;) {
                    int kind = wallKind(fixed, start, alongZ);
                    if (kind == 0) { start++; continue; }
                    int end = start + 1;
                    while (end < minVarying + 16 && wallKind(fixed, end, alongZ) == kind) end++;
                    int length = end - start;
                    int x = alongZ ? fixed : start;
                    int z = alongZ ? start : fixed;
                    addWallVisual(chunk, x, z, alongZ ? 1 : length, alongZ ? length : 1, kind == 2);
                    start = end;
                }
            }
        }
    }

    private static int wallKind(int fixed, int varying, boolean alongZ) {
        var cell = Layout.cell(alongZ ? fixed : varying, alongZ ? varying : fixed);
        if (!cell.fixtureWall()) return 0;
        boolean vertical = cell.courtWall() || cell.inPlots() && cell.sideWall();
        if (vertical != alongZ) return 0;
        return cell.door() ? 2 : 1;
    }

    private static void addWallVisual(ProtoChunk chunk, int x, int z, int sx, int sz, boolean overDoor) {
        int opening = overDoor ? 2 : 0;
        var data = new CompoundTag();
        data.putString("id", "minecraft:block_display");
        var position = new ListTag();
        for (double value : new double[]{x, SURFACE + 1 + opening, z}) position.add(DoubleTag.valueOf(value));
        data.put("Pos", position);
        var glass = new CompoundTag();
        glass.putString("Name", "minecraft:light_blue_stained_glass");
        data.put("block_state", glass);
        var transform = new CompoundTag();
        transform.put("translation", floats(0, 0, 0));
        transform.put("left_rotation", floats(0, 0, 0, 1));
        transform.put("scale", floats(sx, 32 - opening, sz));
        transform.put("right_rotation", floats(0, 0, 0, 1));
        data.put("transformation", transform);
        data.putFloat("width", 48);
        data.putFloat("height", 48);
        data.putFloat("view_range", 1);
        var tags = new ListTag();
        tags.add(net.minecraft.nbt.StringTag.valueOf("hearthgrid_wall"));
        data.put("Tags", tags);
        chunk.addEntity(data);
    }

    private static ListTag floats(float... values) {
        var result = new ListTag();
        for (float value : values) result.add(FloatTag.valueOf(value));
        return result;
    }

    private static void plot(ChunkAccess chunk, BlockPos.MutableBlockPos p, int x, int z, Layout.Cell c) {
        int dx = c.dx(), depth = c.inward();
        if (Math.abs(dx) <= 1 && (depth <= 29 || depth >= 119)) put(chunk, p, x, SURFACE, z, Blocks.STONE_BRICKS);
        if (depth == 123 && Math.abs(dx) <= 2) {
            put(chunk, p, x, SURFACE, z, Math.abs(dx) <= 1 ? Blocks.LAPIS_BLOCK : Blocks.POLISHED_DEEPSLATE);
            for (int y = 1; y <= 4; y++) if (Math.abs(dx) == 2 || y == 4) {
                put(chunk, p, x, SURFACE + y, z, y == 4 && Math.abs(dx) == 2 ?
                    Blocks.SEA_LANTERN : Blocks.POLISHED_DEEPSLATE);
            }
        }
        if (depth < 30 || depth > 40 || Math.abs(dx) > 6) return;
        put(chunk, p, x, SURFACE, z, Blocks.STONE_BRICKS);
        put(chunk, p, x, SURFACE + 1, z, Blocks.SPRUCE_PLANKS);
        for (int y = 2; y <= 5; y++) {
            boolean face = depth == 30 || depth == 40;
            boolean side = Math.abs(dx) == 6;
            if (!face && !side) continue;
            if (depth == 30 && dx == 0 && y <= 3) continue;
            boolean window = y == 3 && (face && Math.abs(dx) >= 2 && Math.abs(dx) <= 4 || side && depth >= 34 && depth <= 36);
            put(chunk, p, x, SURFACE + y, z, window ? Blocks.GLASS : face && side ? Blocks.STRIPPED_SPRUCE_LOG : Blocks.BIRCH_PLANKS);
        }
        int rise = Math.min(3, 6 - Math.abs(dx));
        put(chunk, p, x, SURFACE + 5 + rise, z, Blocks.DARK_OAK_PLANKS);
        if ((depth == 30 || depth == 40) && rise >= 2) {
            for (int y = 6; y < 5 + rise; y++) put(chunk, p, x, SURFACE + y, z, Blocks.SPRUCE_PLANKS);
        }
        if (depth == 30 && dx == 0) door(chunk, p, x, SURFACE + 2, z, c.south() ? Direction.SOUTH : Direction.NORTH);
        if (depth == 38 && dx == 0) {
            Block table = BuiltInRegistries.BLOCK.get(TABLE);
            put(chunk, p, x, SURFACE + 2, z, table == Blocks.AIR ? Blocks.CHISELED_STONE_BRICKS : table);
        }
        if (depth == 39 && dx == -3) put(chunk, p, x, SURFACE + 2, z, Blocks.BARREL);
        if (depth == 39 && dx == 3) put(chunk, p, x, SURFACE + 2, z, Blocks.CRAFTING_TABLE);
        if (dx == 4 && (depth == 36 || depth == 37)) {
            var bed = Blocks.RED_BED.defaultBlockState()
                .setValue(BedBlock.FACING, c.south() ? Direction.NORTH : Direction.SOUTH)
                .setValue(BedBlock.PART, depth == 36 ? BedPart.FOOT : BedPart.HEAD);
            putState(chunk, p, x, SURFACE + 2, z, bed);
        }
    }

    private static void sign(ChunkAccess chunk, BlockPos.MutableBlockPos p, int x, int z, Layout.Cell c) {
        var block = Blocks.SPRUCE_SIGN.defaultBlockState().setValue(StandingSignBlock.ROTATION, c.south() ? 0 : 8);
        var pos = p.set(x, SURFACE + 1, z).immutable();
        chunk.setBlockState(pos, block, false);
        var address = c.address();
        var text = new SignText().setMessage(0, Component.literal("Hearthgrid"))
            .setMessage(1, Component.literal("X: " + address.x()))
            .setMessage(2, Component.literal("Y: " + address.y()))
            .setMessage(3, Component.literal("Plot " + address.plot()));
        // A ProtoChunk block entity has not joined a level yet. Calling the live sign
        // setters here tries to broadcast block updates from a worldgen worker.
        var tag = new CompoundTag();
        tag.putString("id", "minecraft:sign");
        tag.putInt("x", pos.getX());
        tag.putInt("y", pos.getY());
        tag.putInt("z", pos.getZ());
        tag.put("front_text", SignText.DIRECT_CODEC.encodeStart(NbtOps.INSTANCE, text).getOrThrow());
        tag.putBoolean("is_waxed", true);
        chunk.setBlockEntityNbt(tag);
    }

    private static void door(ChunkAccess chunk, BlockPos.MutableBlockPos p, int x, int y, int z, Direction facing) {
        BlockState door = Blocks.SPRUCE_DOOR.defaultBlockState().setValue(DoorBlock.FACING, facing);
        chunk.setBlockState(p.set(x, y, z), door.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER), false);
        chunk.setBlockState(p.set(x, y + 1, z), door.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER), false);
    }

    private static void put(ChunkAccess chunk, BlockPos.MutableBlockPos p, int x, int y, int z, Block block) {
        putState(chunk, p, x, y, z, block.defaultBlockState());
    }

    private static void putState(ChunkAccess chunk, BlockPos.MutableBlockPos p, int x, int y, int z, BlockState state) {
        p.set(x, y, z);
        chunk.setBlockState(p, state, false);
        if (state.getBlock() instanceof EntityBlock) {
            // Minecraft creates the real entity on promotion to a LevelChunk; do not initialize other mods on a worldgen worker.
            CompoundTag tag = new CompoundTag();
            tag.putString("id", "DUMMY");
            tag.putInt("x", x);
            tag.putInt("y", y);
            tag.putInt("z", z);
            chunk.setBlockEntityNbt(tag);
        }
    }
}
