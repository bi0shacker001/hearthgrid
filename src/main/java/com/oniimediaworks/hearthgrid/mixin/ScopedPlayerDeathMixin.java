package com.oniimediaworks.hearthgrid.mixin;
import com.oniimediaworks.hearthgrid.KeepInventoryScope;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.oniimediaworks.hearthgrid.HearthgridRuntime;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import org.spongepowered.asm.mixin.Mixin;
@Mixin(ServerPlayer.class)
abstract class ScopedPlayerDeathMixin {
    @WrapMethod(method="die")
    private void hearthgrid$die(DamageSource cause,Operation<Void> original) {
        ServerPlayer player=(ServerPlayer)(Object)this;
        if(player.level().dimension()==HearthgridRuntime.HOME)
            KeepInventoryScope.run(()->original.call(cause));
        else original.call(cause);
    }
    @WrapMethod(method="restoreFrom")
    private void hearthgrid$restore(ServerPlayer previous,boolean all,Operation<Void> original) {
        if(previous.level().dimension()==HearthgridRuntime.HOME)
            KeepInventoryScope.run(()->original.call(previous,all));
        else original.call(previous,all);
    }
}
