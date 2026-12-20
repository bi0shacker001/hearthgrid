package com.oniimediaworks.hearthgrid.mixin;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.oniimediaworks.hearthgrid.HearthgridRuntime;
import java.util.Collection;
import java.util.function.Predicate;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.commands.KillCommand;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(KillCommand.class)
abstract class KillCommandMixin {
    @ModifyArg(method="register",at=@At(value="INVOKE",target="Lcom/mojang/brigadier/builder/LiteralArgumentBuilder;requires(Ljava/util/function/Predicate;)Lcom/mojang/brigadier/builder/ArgumentBuilder;",remap=false))
    private static Predicate<CommandSourceStack> hearthgrid$selfOnly(Predicate<CommandSourceStack> original){
        return source->original.test(source)||HearthgridRuntime.canSelfKill(source);
    }
    @ModifyArg(method="register",at=@At(value="INVOKE",target="Lcom/mojang/brigadier/builder/LiteralArgumentBuilder;then(Lcom/mojang/brigadier/builder/ArgumentBuilder;)Lcom/mojang/brigadier/builder/ArgumentBuilder;",remap=false))
    private static ArgumentBuilder<CommandSourceStack,?> hearthgrid$keepTargetsOperatorOnly(ArgumentBuilder<CommandSourceStack,?> argument){
        return argument.requires(source->source.hasPermission(2));
    }
    @Inject(method="kill",at=@At("HEAD"),cancellable=true)
    private static void hearthgrid$checkTarget(CommandSourceStack source,Collection<? extends Entity> targets,CallbackInfoReturnable<Integer> result){
        if(!source.hasPermission(2)&&(!HearthgridRuntime.canSelfKill(source)||targets.size()!=1||targets.iterator().next()!=source.getEntity())){
            source.sendFailure(Component.literal("Only self-rescue is available in Hearthgrid."));
            result.setReturnValue(0);
        }
    }
}
