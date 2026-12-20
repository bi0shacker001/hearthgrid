package com.oniimediaworks.hearthgrid;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.material.PushReaction;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.registries.DeferredRegister;

@Mod(Hearthgrid.ID)
public final class Hearthgrid {
    public static final String ID = "hearthgrid";
    private static final DeferredRegister<Block> BLOCKS = DeferredRegister.create(Registries.BLOCK, ID);
    private static final DeferredRegister<MapCodec<? extends ChunkGenerator>> GENERATORS =
        DeferredRegister.create(Registries.CHUNK_GENERATOR, ID);
    static final java.util.function.Supplier<Block> GLASS = BLOCKS.register("boundary_glass", () -> new BoundaryGlass(
        BlockBehaviour.Properties.of().strength(-1.0F, 3_600_000.0F).noOcclusion()
            .sound(SoundType.GLASS).pushReaction(PushReaction.BLOCK).noLootTable()));
    static {
        GENERATORS.register("neighborhood", () -> NeighborhoodGenerator.CODEC);
    }
    public Hearthgrid(IEventBus bus) {
        BLOCKS.register(bus);
        GENERATORS.register(bus);
    }
    private static final class BoundaryGlass extends TransparentBlock {
        private BoundaryGlass(Properties settings) { super(settings); }
    }
}
