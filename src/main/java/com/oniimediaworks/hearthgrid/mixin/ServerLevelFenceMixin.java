package com.oniimediaworks.hearthgrid.mixin;
import com.oniimediaworks.hearthgrid.HearthgridRuntime;
import java.util.function.BooleanSupplier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
@Mixin(ServerLevel.class)
abstract class ServerLevelFenceMixin {
    @Shadow @Final private PersistentEntitySectionManager<Entity> entityManager;
    @Inject(method="tick",at=@At("HEAD"),cancellable=true)
    private void hearthgrid$freeze(BooleanSupplier limit,CallbackInfo ci) {
        var level=(ServerLevel)(Object)this;
        if(HearthgridRuntime.freezeHomeTicks(level)) {
            level.getChunkSource().tick(limit,false);
            entityManager.tick();
            ci.cancel();
        }
    }
}
