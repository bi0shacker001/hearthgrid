package com.oniimediaworks.hearthgrid;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.registries.DeferredRegister;

@Mod(Hearthgrid.ID)
public final class Hearthgrid {
    public static final String ID = "hearthgrid";
    private static final DeferredRegister<MapCodec<? extends ChunkGenerator>> GENERATORS =
        DeferredRegister.create(Registries.CHUNK_GENERATOR, ID);
    static {
        GENERATORS.register("neighborhood", () -> NeighborhoodGenerator.CODEC);
    }
    public Hearthgrid(IEventBus bus) { GENERATORS.register(bus); HearthgridRuntime.register(); }
}
