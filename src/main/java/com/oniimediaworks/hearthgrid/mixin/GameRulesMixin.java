package com.oniimediaworks.hearthgrid.mixin;
import com.oniimediaworks.hearthgrid.KeepInventoryScope;
import net.minecraft.world.level.GameRules;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
@Mixin(GameRules.class)
abstract class GameRulesMixin {
    @Inject(method="getBoolean",at=@At("HEAD"),cancellable=true)
    private void hearthgrid$keep(GameRules.Key<GameRules.BooleanValue> key,CallbackInfoReturnable<Boolean> result){
        if(key==GameRules.RULE_KEEPINVENTORY && KeepInventoryScope.active())result.setReturnValue(true);
    }
}
