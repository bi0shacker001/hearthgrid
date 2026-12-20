package com.oniimediaworks.hearthgrid;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.oniimediaworks.hearthgrid.Layout.Address;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.ExplosionEvent;
import net.neoforged.neoforge.event.level.PistonEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

public final class HearthgridRuntime {
    public static final ResourceKey<Level> HOME=ResourceKey.create(Registries.DIMENSION,ResourceLocation.fromNamespaceAndPath("hearthgrid","home"));
    private static final Map<MinecraftServer,State> SERVERS=new HashMap<>();
    private static final org.slf4j.Logger LOG=com.mojang.logging.LogUtils.getLogger();
    private HearthgridRuntime() {}

    static void register() {
        var bus=NeoForge.EVENT_BUS;
        bus.addListener(HearthgridRuntime::commands);
        bus.addListener(HearthgridRuntime::start);
        bus.addListener(HearthgridRuntime::stop);
        bus.addListener(HearthgridRuntime::serverTick);
        bus.addListener(HearthgridRuntime::portalTick);
        bus.addListener(HearthgridRuntime::breakBlock);
        bus.addListener(HearthgridRuntime::placeBlock);
        bus.addListener(HearthgridRuntime::clickBlock);
        bus.addListener(HearthgridRuntime::clickEntity);
        bus.addListener(HearthgridRuntime::clickEntitySpecific);
        bus.addListener(HearthgridRuntime::explode);
        bus.addListener(HearthgridRuntime::piston);
        bus.addListener(HearthgridRuntime::clonePlayer);
        bus.addListener(HearthgridRuntime::respawn);
        bus.addListener(HearthgridRuntime::dimensionChanged);
    }

    static final class State {
        final ServerLevel world;
        final ClaimBook claims;
        final PlotTransfer transfer;
        final RelocationRequests requests;
        final Set<UUID> homeDeaths=new HashSet<>();
        final Map<UUID,Long> portalCooldown=new HashMap<>();
        private boolean startingTransfer;
        State(ServerLevel world,Path directory) throws IOException {
            this.world=world;
            claims=new ClaimBook(directory.resolve("claims.dat"),world,this);
            transfer=new PlotTransfer(world,directory.resolve("transfers"),claims);
            requests=new RelocationRequests(claims,plan->{
                if (frozen()) return false;
                startingTransfer=true;
                try{return transfer.start(plan);}
                catch(IOException e){throw new IllegalStateException("Could not journal the transfer.",e);}
                finally{startingTransfer=false;}
            });
        }
        boolean frozen(){return startingTransfer || claims.hasReservations() || (transfer!=null && transfer.isActive());}
    }
    public static boolean freezeHomeTicks(ServerLevel level) {
        if(level.dimension()!=HOME)return false;
        State s=SERVERS.get(level.getServer());
        return s!=null&&s.frozen();
    }
    private static void start(ServerStartedEvent e) {
        MinecraftServer server=e.getServer();
        ServerLevel home=server.getLevel(HOME);
        if(home==null)return;
        try{SERVERS.put(server,new State(home,server.getWorldPath(LevelResource.ROOT).resolve("hearthgrid")));}
        catch(IOException|RuntimeException ex){LOG.error("Hearthgrid unavailable: could not reconcile persisted plot state",ex);}
    }
    private static void stop(ServerStoppedEvent e){SERVERS.remove(e.getServer());}
    private static void serverTick(ServerTickEvent.Post e){var s=SERVERS.get(e.getServer());if(s!=null)s.transfer.tick();}
    private static State state(MinecraftServer server) {
        State s=SERVERS.get(server);if(s==null)throw new IllegalStateException("Hearthgrid is not ready.");return s;
    }
    private static void commands(RegisterCommandsEvent e) {
        CommandDispatcher<CommandSourceStack> d=e.getDispatcher();
        TemplateService.register(d);
        d.register(Commands.literal("hearthgrid")
            .then(Commands.literal("home").executes(c->guard(c.getSource(),()->{
                var p=player(c.getSource());enter(p,state(c.getSource().getServer()),false);return 1;})))
            .then(Commands.literal("rescue").executes(c->guard(c.getSource(),()->{
                var p=player(c.getSource());if(p.level().dimension()!=HOME)throw new IllegalStateException("Rescue only works in Hearthgrid.");
                enter(p,state(c.getSource().getServer()),true);return 1;})))
            .then(Commands.literal("permit").then(Commands.argument("player",EntityArgument.player())
                .executes(c->permit(c.getSource(),EntityArgument.getPlayer(c,"player"),true))))
            .then(Commands.literal("unpermit").then(Commands.argument("player",EntityArgument.player())
                .executes(c->permit(c.getSource(),EntityArgument.getPlayer(c,"player"),false))))
            .then(Commands.literal("move").then(Commands.argument("address",StringArgumentType.greedyString()).executes(c->guard(c.getSource(),()->{
                var p=player(c.getSource());var s=state(c.getSource().getServer());
                var plan=s.requests.requestMove(p.getUUID(),address(StringArgumentType.getString(c,"address")));
                p.sendSystemMessage(Component.literal("Confirm your move with /hearthgrid accept "+plan.id()));return 1;}))))
            .then(Commands.literal("swap").then(Commands.argument("player",EntityArgument.player()).executes(c->{
                var target=EntityArgument.getPlayer(c,"player");
                return guard(c.getSource(),()->{
                    var p=player(c.getSource());var s=state(c.getSource().getServer());
                    var plan=s.requests.requestSwap(p.getUUID(),target.getUUID());
                    target.sendSystemMessage(Component.literal(p.getGameProfile().getName()+" requests an exchange of your plots and private builds. /hearthgrid accept "+plan.id()));
                    c.getSource().sendSuccess(()->Component.literal("Swap request sent. It expires in five minutes."),false);return 1;});})))
            .then(Commands.literal("accept").then(Commands.argument("request",UuidArgument.uuid()).executes(c->guard(c.getSource(),()->{
                var p=player(c.getSource());var s=state(c.getSource().getServer());
                var id=s.requests.accept(p.getUUID(),UuidArgument.getUuid(c,"request"));
                c.getSource().sendSuccess(()->Component.literal("Transfer reserved: "+id+". It is not complete yet."),false);return 1;}))))
            .then(Commands.literal("cancel").then(Commands.argument("request",UuidArgument.uuid()).executes(c->guard(c.getSource(),()->{
                state(c.getSource().getServer()).requests.cancel(player(c.getSource()).getUUID(),UuidArgument.getUuid(c,"request"));
                c.getSource().sendSuccess(()->Component.literal("Request cancelled."),false);return 1;}))))
            .then(Commands.literal("seed").requires(c->c.hasPermission(2)).then(Commands.argument("address",StringArgumentType.greedyString())
                .executes(c->guard(c.getSource(),()->{
                    State s=state(c.getSource().getServer()); Address a=address(StringArgumentType.getString(c,"address"));
                    if(s.frozen()||!s.claims.legal(a)||s.claims.owner(a)!=null)throw new IllegalStateException("Only a legal vacant, unreserved plot can be seeded.");
                    TemplateService.ensurePlaced(s.world,a);
                    c.getSource().sendSuccess(()->Component.literal("Vacant plot "+a+" is seeded. Ownership unchanged."),true);return 1;}))))
            .then(Commands.literal("city").requires(c->c.hasPermission(2))
                .then(Commands.argument("entry",BlockPosArgument.blockPos()).then(Commands.argument("arrival",BlockPosArgument.blockPos())
                    .executes(c->guard(c.getSource(),()->{
                        if (c.getSource().getLevel().dimension()!=Level.OVERWORLD) throw new IllegalStateException("Configure the portal in the Overworld starter city.");
                        BlockPos entry=BlockPosArgument.getBlockPos(c,"entry"),arrival=BlockPosArgument.getBlockPos(c,"arrival");
                        if(entry.distManhattan(arrival)<4)throw new IllegalStateException("Put the arrival at least four blocks away from the entry pad.");
                        state(c.getSource().getServer()).claims.city(new ClaimBook.City(entry.immutable(),arrival.immutable()));
                        c.getSource().sendSuccess(()->Component.literal("Configured the starter city portal. First join and world spawn are unchanged."),true);return 1;}))))));
    }
    private static int guard(CommandSourceStack src, Checked run) {
        try{return run.run();}
        catch(CommandSyntaxException ex){src.sendFailure(Component.literal(ex.getMessage()));return 0;}
        catch(IllegalArgumentException|IllegalStateException|RelocationRequests.Refusal ex){src.sendFailure(Component.literal(ex.getMessage()));return 0;}
    }
    @FunctionalInterface interface Checked{int run()throws CommandSyntaxException;}
    private static ServerPlayer player(CommandSourceStack src)throws CommandSyntaxException{return src.getPlayerOrException();}
    private static Address address(String value) {
        String[] parts=value.split(",",-1);
        if(parts.length!=3||parts[2].length()!=1)throw new IllegalArgumentException("Use x,y,a–f (y is Minecraft Z).");
        return new Address(Integer.parseInt(parts[0]),Integer.parseInt(parts[1]),parts[2].charAt(0));
    }
    private static int permit(CommandSourceStack src,ServerPlayer visitor,boolean allow){return guard(src,()->{
        var p=player(src); state(src.getServer()).claims.allow(p.getUUID(),visitor.getUUID(),allow);
        src.sendSuccess(()->Component.literal(allow?"Visitor access granted, without build permission.":"Visitor access revoked."),false);return 1;});}
    private static void enter(ServerPlayer p,State s,boolean rescue){
        if(s.frozen())throw new IllegalStateException("Hearthgrid is temporarily paused for a plot transfer.");
        if(p.level().dimension()!=HOME){
            var city=s.claims.city();
            if(p.level().dimension()!=Level.OVERWORLD || city==null || p.blockPosition().distManhattan(city.entry())>3)
                throw new IllegalStateException("Use the Hearthgrid portal in the starter city.");
        }
        Address a=rescue?s.claims.home(p.getUUID()).orElseThrow(()->new IllegalStateException("No home assigned.")):s.claims.assign(p.getUUID());
        if(s.claims.reserved(a))throw new IllegalStateException("This plot is being transferred.");
        int z=a.frontZ()+(a.south()?-3:3);
        s.world.getChunk(a.centerX()>>4,z>>4);
        BlockPos spot=new BlockPos(a.centerX(),37,z);
        if(!s.world.isEmptyBlock(spot)||!s.world.isEmptyBlock(spot.above()))throw new IllegalStateException("Your protected landing pad is obstructed.");
        p.teleportTo(s.world,spot.getX()+0.5,spot.getY(),spot.getZ()+0.5,a.south()?180f:0f,0f);
        s.portalCooldown.put(p.getUUID(),p.serverLevel().getGameTime()+30);
        p.sendSystemMessage(Component.literal("Home address: "+a));
    }
    private static void portalTick(PlayerTickEvent.Post e){
        if(!(e.getEntity() instanceof ServerPlayer p))return;
        State s=SERVERS.get(p.serverLevel().getServer());
        if(s==null||s.frozen()||s.claims.city()==null)return;
        long t=p.serverLevel().getGameTime(); if(s.portalCooldown.getOrDefault(p.getUUID(),0L)>t)return;
        var pos=p.blockPosition();
        if(p.level().dimension()==Level.OVERWORLD&&pos.equals(s.claims.city().entry())){
            s.portalCooldown.put(p.getUUID(),t+60);
            try{enter(p,s,false);}catch(IllegalStateException ex){p.sendSystemMessage(Component.literal(ex.getMessage()));}return;
        }
        if(p.level().dimension()!=HOME||pos.getY()<37||pos.getY()>39)return;
        var c=Layout.cell(pos.getX(),pos.getZ());
        if(!c.inPlots()||c.inward()!=123||Math.abs(c.dx())>1)return;
        UUID owner=s.claims.owner(c.address());
        if(!(p.getUUID().equals(owner)||s.claims.guest(owner,p.getUUID())))return;
        var city=s.claims.city();ServerLevel overworld=p.serverLevel().getServer().overworld();
        if(!overworld.isEmptyBlock(city.arrival())||!overworld.isEmptyBlock(city.arrival().above()))return;
        p.teleportTo(overworld,city.arrival().getX()+0.5,city.arrival().getY(),city.arrival().getZ()+0.5,0,0);
        s.portalCooldown.put(p.getUUID(),overworld.getGameTime()+30);
    }

    private static boolean edit(Level level,BlockPos pos,net.minecraft.world.entity.Entity actor,boolean interaction) {
        if(level.dimension()!=HOME||!(level instanceof ServerLevel serverLevel))return true;
        State s=SERVERS.get(serverLevel.getServer());if(s==null||s.frozen())return false;
        if(!(actor instanceof ServerPlayer p))return false;
        if(p.hasPermissions(2))return true;
        var c=Layout.cell(pos.getX(),pos.getZ());
        if(c.inPlots()){
            var a=c.address();
            if(s.claims.reserved(a))return false;
            UUID owner=s.claims.owner(a);
            boolean access=p.getUUID().equals(owner);
            if(interaction)return (!c.fixtureWall()||c.door())&&(access||s.claims.guest(owner,p.getUUID()));
            return access&&!c.fixtureWall()&&!fixtureReserve(c,pos);
        }
        return c.inCourt()&&!c.courtWall()&&s.claims.enrolled(p.getUUID(),c.nx(),c.ny());
    }
    private static boolean fixtureReserve(Layout.Cell c,BlockPos p){return c.inward()<=5||c.inward()>=119||p.getY()<=-64;}
    private static void breakBlock(BlockEvent.BreakEvent e){if(e.getLevel() instanceof Level l&&!edit(l,e.getPos(),e.getPlayer(),false))e.setCanceled(true);}
    private static void placeBlock(BlockEvent.EntityPlaceEvent e){
        if(!(e.getLevel() instanceof Level l))return;
        if(!edit(l,e.getPos(),e.getEntity(),false)){e.setCanceled(true);return;}
        if(e instanceof BlockEvent.EntityMultiPlaceEvent many)for(var part:many.getReplacedBlockSnapshots())
            if(!edit(l,part.getPos(),e.getEntity(),false)){e.setCanceled(true);return;}
    }
    private static void clickBlock(PlayerInteractEvent.RightClickBlock e){if(!edit(e.getLevel(),e.getPos(),e.getEntity(),true))e.setCanceled(true);}
    private static void clickEntity(PlayerInteractEvent.EntityInteract e){if(!edit(e.getLevel(),e.getTarget().blockPosition(),e.getEntity(),true))e.setCanceled(true);}
    private static void clickEntitySpecific(PlayerInteractEvent.EntityInteractSpecific e){if(!edit(e.getLevel(),e.getTarget().blockPosition(),e.getEntity(),true))e.setCanceled(true);}
    private static void explode(ExplosionEvent.Detonate e){if(e.getLevel().dimension()==HOME)e.getAffectedBlocks().clear();}
    private static void piston(PistonEvent.Pre e){if(e.getLevel() instanceof ServerLevel l&&l.dimension()==HOME)e.setCanceled(true);}
    public static boolean canSelfKill(CommandSourceStack source) {
        if (!(source.getEntity() instanceof ServerPlayer p)||p.level().dimension()!=HOME) return false;
        State s=SERVERS.get(source.getServer());
        return s!=null&&!s.frozen()&&s.claims.home(p.getUUID()).isPresent();
    }
    private static void dimensionChanged(PlayerEvent.PlayerChangedDimensionEvent e) {
        if(e.getEntity() instanceof ServerPlayer p&&(e.getFrom()==HOME||e.getTo()==HOME))
            p.serverLevel().getServer().getCommands().sendCommands(p);
    }
    private static void clonePlayer(PlayerEvent.Clone e){
        if(e.isWasDeath()&&e.getOriginal().level().dimension()==HOME&&e.getEntity() instanceof ServerPlayer p){
            State s=SERVERS.get(p.serverLevel().getServer());
            if(s!=null)s.homeDeaths.add(p.getUUID());
        }
    }
    private static void respawn(PlayerEvent.PlayerRespawnEvent e){
        if(!(e.getEntity() instanceof ServerPlayer p))return;
        State s=SERVERS.get(p.serverLevel().getServer());
        if(s!=null&&s.homeDeaths.remove(p.getUUID())&&s.claims.home(p.getUUID()).isPresent()&&!s.frozen()){
            Address a=s.claims.home(p.getUUID()).orElseThrow();
            int z=a.frontZ()+(a.south()?-3:3);
            s.world.getChunk(a.centerX()>>4,z>>4);
            p.teleportTo(s.world,a.centerX()+0.5,37,z+0.5,a.south()?180:0,0);
        }
    }
}
