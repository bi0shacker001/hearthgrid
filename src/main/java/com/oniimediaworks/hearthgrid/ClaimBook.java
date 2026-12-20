package com.oniimediaworks.hearthgrid;

import com.oniimediaworks.hearthgrid.Layout.Address;
import com.oniimediaworks.hearthgrid.RelocationRequests.*;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.border.WorldBorder;

final class ClaimBook implements Claims, PlotTransfer.Authority {
    record City(BlockPos entry, BlockPos arrival) {}
    private final Path path;
    private final ServerLevel home;
    private final Map<UUID,Address> homes = new HashMap<>();
    private final Map<Address,UUID> owners = new HashMap<>();
    private final Map<Address,Long> epochs = new HashMap<>();
    private final Map<UUID,Set<UUID>> guests = new HashMap<>();
    private final Map<UUID,Plan> reserved = new HashMap<>();
    private final Map<UUID,Boolean> terminal = new HashMap<>();
    private final HearthgridRuntime.State state;
    private long next;
    private City city;

    ClaimBook(Path path, ServerLevel home, HearthgridRuntime.State state) throws IOException {
        this.path=path; this.home=home; this.state=state;
        if (Files.exists(path)) load(NbtIo.readCompressed(path, NbtAccounter.create(32L*1024*1024)));
    }

    @Override public Optional<Address> home(UUID owner) { return Optional.ofNullable(homes.get(owner)); }
    @Override public Optional<Claim> claim(Address a) {
        if (!legal(a)) return Optional.empty();
        return Optional.of(new Claim(a, owners.get(a), epochs.getOrDefault(a,0L)));
    }
    UUID owner(Address a) { return owners.get(a); }
    boolean guest(UUID owner, UUID visitor) { return owner!=null && guests.getOrDefault(owner, Set.of()).contains(visitor); }
    boolean reserved(Address a) { return reserved.values().stream().anyMatch(p->p.from().address().equals(a)||p.to().address().equals(a)); }
    boolean hasReservations() { return !reserved.isEmpty(); }
    boolean enrolled(UUID owner,int x,int y) {
        Address a=homes.get(owner);
        return a!=null && a.x()==x && a.y()==y;
    }
    City city() { return city; }

    void city(City value) { change(() -> city=value); }
    void allow(UUID owner,UUID visitor, boolean allow) {
        if (!homes.containsKey(owner) || owner.equals(visitor)) throw new IllegalStateException("You need your own plot and another player.");
        change(() -> {
            Set<UUID> entries=guests.computeIfAbsent(owner,k->new HashSet<>());
            if(allow) entries.add(visitor); else entries.remove(visitor);
        });
    }

    Address assign(UUID player) {
        Address existing=homes.get(player);
        if(existing!=null) {
            if(reserved(existing)) throw new IllegalStateException("Your plot is being transferred.");
            return existing;
        }
        long index=next;
        for(int attempt=0;attempt<4096;attempt++) {
            Address a=sequence(index++);
            if (!legal(a) || owners.containsKey(a) || reserved(a)) continue;
            TemplateService.ensurePlaced(home,a);
            long cursor=index;
            change(()->{bind(player,a);next=cursor;});
            return a;
        }
        throw new IllegalStateException("No vacant legal plot in the allocation window. Check the world border.");
    }

    boolean legal(Address a) {
        long x=(long)a.x()*Layout.WIDTH, z=(long)a.y()*Layout.DEPTH;
        if (x+Layout.X0<-29_999_984 || x+Layout.X1>=29_999_984
                 || z+Layout.NORTH<-29_999_984 || z+Layout.SOUTH>=29_999_984) return false;
        WorldBorder b=home.getWorldBorder();
        return b.isWithinBounds(BlockPos.containing(x+Layout.X0,36,z+Layout.NORTH))
            && b.isWithinBounds(BlockPos.containing(x+Layout.X1,36,z+Layout.SOUTH));
    }

    private static Address sequence(long n) {
        long tile=n/6;
        if(tile==0) return new Address(0,0,(char)('a'+n%6));
        long ring=(long)Math.ceil((Math.sqrt(tile+1.0)-1)/2);
        long offset=tile-(2*ring-1)*(2*ring-1), side=2*ring;
        long x,y;
        if(offset<side) { x=ring; y=-ring+1+offset; }
        else if(offset<2*side) { x=ring-1-(offset-side); y=ring; }
        else if(offset<3*side) { x=-ring; y=ring-1-(offset-2*side); }
        else { x=-ring+1+(offset-3*side); y=-ring; }
        return new Address(Math.toIntExact(x),Math.toIntExact(y),(char)('a'+n%6));
    }

    @Override public boolean reserve(Plan p) {
        if (terminal.containsKey(p.id())) return false;
        if (Objects.equals(reserved.get(p.id()),p)) return true;
        if (hasReservations() || !current(p.from()) || !current(p.to())) return false;
        change(()->reserved.put(p.id(),p));
        return true;
    }
    @Override public boolean frozen(Plan p) {
        return Objects.equals(reserved.get(p.id()),p) && state.frozen();
    }
    @Override public boolean vacancyMatchesActiveTemplate(Plan p) {
        return p.kind()!=Kind.MOVE || TemplateService.vacancyMatchesActiveTemplate(home,p.to().address());
    }
    @Override public void commit(Plan p) {
        Boolean done=terminal.get(p.id());
        if(Boolean.TRUE.equals(done)) return;
        if(done!=null || !Objects.equals(reserved.get(p.id()),p) || !current(p.from()) || !current(p.to()))
            throw new IllegalStateException("Cannot commit changed claims.");
        change(()->{
            UUID left=p.from().owner(), right=p.to().owner();
            owners.remove(p.from().address()); owners.remove(p.to().address());
            homes.remove(left);
            if(right!=null) homes.remove(right);
            bind(left,p.to().address());
            if(right!=null) bind(right,p.from().address());
            else epochs.merge(p.from().address(),1L,Math::addExact);
            terminal.put(p.id(),true);
        });
    }
    @Override public void abort(Plan p) {
        if (terminal.containsKey(p.id())) return;
        if(Objects.equals(reserved.get(p.id()),p)) change(()->terminal.put(p.id(),false));
    }
    @Override public void release(Plan p) {
        if (terminal.containsKey(p.id()) && Objects.equals(reserved.get(p.id()),p))
            change(()->reserved.remove(p.id()));
    }
    private boolean current(Claim expected) {
        return claim(expected.address()).filter(expected::equals).isPresent()
            && (expected.owner()==null || Objects.equals(homes.get(expected.owner()),expected.address()));
    }

    private void bind(UUID player,Address a) {
        if (homes.putIfAbsent(player,a)!=null || owners.putIfAbsent(a,player)!=null)
            throw new IllegalStateException("Conflicting plot ownership.");
        epochs.merge(a,1L,Math::addExact);
    }
    private void change(Runnable action) {
        CompoundTag before=serialize();
        try { action.run(); save(); }
        catch (IOException | RuntimeException e) {
            load(before);
            throw new IllegalStateException("Hearthgrid could not safely save claim changes.",e);
        }
    }
    private void save() throws IOException {
        Files.createDirectories(path.getParent());
        Path tmp=Files.createTempFile(path.getParent(),"claims-",".tmp");
        try {
            NbtIo.writeCompressed(serialize(),tmp);
            try (var file=FileChannel.open(tmp,StandardOpenOption.WRITE)) { file.force(true); }
            Files.move(tmp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            // Atomic replacement is already visible; directory durability is best-effort on platforms that disallow fsync.
            try (var dir=FileChannel.open(path.getParent(),StandardOpenOption.READ)) { dir.force(true); }
            catch (IOException ignored) {}
        } finally { Files.deleteIfExists(tmp); }
    }
    private CompoundTag serialize() {
        var data=new CompoundTag(); data.putInt("version",1); data.putLong("next",next);
        var plots=new ListTag();
        epochs.forEach((a,e)->{var c=address(a);c.putLong("epoch",e);UUID u=owners.get(a);if(u!=null)c.putUUID("owner",u);plots.add(c);});
        data.put("plots",plots);
        var visitors=new ListTag();
        guests.forEach((u,set)->set.forEach(v->{ var g=new CompoundTag();g.putUUID("owner",u);g.putUUID("guest",v);visitors.add(g);}));
        data.put("guests",visitors);
        var pending=new ListTag();
        reserved.values().forEach(p->{var e=new CompoundTag();e.putUUID("id",p.id());e.putString("kind",p.kind().name());
            e.put("from",snapshot(p.from()));e.put("to",snapshot(p.to()));pending.add(e);});
        data.put("reserved",pending);
        var outcomes=new ListTag();
        terminal.forEach((id,ok)->{var e=new CompoundTag();e.putUUID("id",id);e.putBoolean("committed",ok);outcomes.add(e);});
        data.put("terminal",outcomes);
        if(city!=null){data.putLong("entry",city.entry().asLong());data.putLong("arrival",city.arrival().asLong());}
        return data;
    }
    private void load(CompoundTag data) {
        if(data.getInt("version")!=1) throw new IllegalStateException("Unsupported Hearthgrid claim data.");
        homes.clear();owners.clear();epochs.clear();guests.clear();reserved.clear();terminal.clear();next=data.getLong("next");
        city=data.contains("entry")?new City(BlockPos.of(data.getLong("entry")),BlockPos.of(data.getLong("arrival"))):null;
        for(Tag v:data.getList("plots",Tag.TAG_COMPOUND)) {
            var e=(CompoundTag)v; var a=address(e);
            if(epochs.putIfAbsent(a,e.getLong("epoch"))!=null) throw new IllegalStateException("Duplicate plot.");
            if(e.hasUUID("owner")) {UUID u=e.getUUID("owner"); if(homes.putIfAbsent(u,a)!=null)throw new IllegalStateException("Duplicate owner.");owners.put(a,u);}
        }
        for(Tag v:data.getList("guests",Tag.TAG_COMPOUND)){var e=(CompoundTag)v;guests.computeIfAbsent(e.getUUID("owner"),u->new HashSet<>()).add(e.getUUID("guest"));}
        for(Tag v:data.getList("reserved",Tag.TAG_COMPOUND)){var e=(CompoundTag)v;var id=e.getUUID("id");
            reserved.put(id,new Plan(id,Kind.valueOf(e.getString("kind")),snapshot(e.getCompound("from")),snapshot(e.getCompound("to"))));}
        for(Tag v:data.getList("terminal",Tag.TAG_COMPOUND)){var e=(CompoundTag)v;terminal.put(e.getUUID("id"),e.getBoolean("committed"));}
    }
    private static CompoundTag address(Address a) {
        var t=new CompoundTag();t.putInt("x",a.x());t.putInt("y",a.y());t.putString("plot",Character.toString(a.plot()));return t;
    }
    private static Address address(CompoundTag t) {return new Address(t.getInt("x"),t.getInt("y"),t.getString("plot").charAt(0));}
    private static CompoundTag snapshot(Claim c) {
        var t=address(c.address());t.putLong("epoch",c.epoch());if(c.owner()!=null)t.putUUID("owner",c.owner());return t;
    }
    private static Claim snapshot(CompoundTag t) {return new Claim(address(t),t.hasUUID("owner")?t.getUUID("owner"):null,t.getLong("epoch"));}
}
