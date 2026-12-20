package com.oniimediaworks.hearthgrid;

import com.mojang.logging.LogUtils;
import com.oniimediaworks.hearthgrid.Layout.Address;
import com.oniimediaworks.hearthgrid.RelocationRequests.Claim;
import com.oniimediaworks.hearthgrid.RelocationRequests.Kind;
import com.oniimediaworks.hearthgrid.RelocationRequests.Plan;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.ticks.LevelChunkTicks;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Crash-replayable plot-content worker. All world and authority operations run on the server thread.
 * This must not be enabled until the authority provides a durable fence plus a full dimension tick
 * and task/automation gate. We deliberately refuse to serialize unknown entities or block entities.
 */
public final class PlotTransfer {
    public interface Authority {
        /** Idempotently reserve both exact claim epochs; false promises that nothing was reserved. */
        boolean reserve(Plan plan);
        /** Both volumes isolated from players, ticks, scheduled tasks, and direct mod writes. */
        boolean frozen(Plan plan);
        /** Destination is the clean current starter template, not merely unclaimed. */
        boolean vacancyMatchesActiveTemplate(Plan plan);
        /** Idempotently commit ownership and claims. Keep fence held until release. */
        void commit(Plan plan);
        /** Idempotently abort claims. Keep fence held until release. Safe even if not reserved. */
        void abort(Plan plan);
        /** Idempotent release; invoked only after a durable terminal marker. */
        void release(Plan plan);
    }

    private enum Phase {
        INTENT, CAPTURE, APPLY, VERIFY, COMMIT, RESTORE, VERIFY_RESTORE, ABORT, DONE, ABORTED
    }
    private static final Logger LOG = LogUtils.getLogger();
    private static final int FORMAT = 1, SIDE = 128, TILE = 16, TILES = SIDE / TILE, SLICE = 64;
    private static final int PAGE = TILE * TILE * SLICE, BATCH = 8192;
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static final int MAX_NBT = 16 * 1024 * 1024;
    private static final Set<String> STOCK_PORTABLE_BES = Set.of(
        "minecraft:barrel", "minecraft:bed", "minecraft:chest", "minecraft:trapped_chest",
        "minecraft:shulker_box", "minecraft:sign", "minecraft:hanging_sign", "minecraft:banner",
        "minecraft:decorated_pot", "minecraft:furnace", "minecraft:blast_furnace", "minecraft:smoker",
        "minecraft:brewing_stand"
    );
    private static final class Refused extends RuntimeException {
        Refused(String why) { super(why); }
    }
    private static final class NotLoaded extends RuntimeException {
        NotLoaded() { super(null, null, false, false); }
    }
    private static final NotLoaded NOT_LOADED = new NotLoaded();
    private static final TicketType<UUID> TRANSFER_TICKET = TicketType.create("hearthgrid_transfer", UUID::compareTo);

    private final ServerLevel home;
    private final Path journal;
    private final Authority authority;
    private final int minY, maxY, slices, pages;
    private final Thread thread;
    private Active active;
    private boolean stalled;

    private static final class Active {
        final Plan plan;
        final Path directory;
        Phase phase;
        int side, page, offset;
        Page data;
        boolean preflightDone, hasTickets;
        List<ChunkPos> diskChunks;
        CompletableFuture<Optional<CompoundTag>> diskRead;
        CompoundTag diskExpected;
        int diskIndex;
        Active(Plan plan, Path directory, Phase phase) {
            this.plan = plan;
            this.directory = directory;
            this.phase = phase;
        }
        void resetCursor() {
            side = 0; page = 0; offset = 0; data = null; preflightDone = false;
            diskChunks = null; diskRead = null; diskExpected = null; diskIndex = 0;
        }
    }
    private static final class Page {
        final int[] states = new int[PAGE];
        final ArrayList<BlockState> palette = new ArrayList<>();
        final Map<BlockState, Integer> reverse = new HashMap<>();
        final Map<Integer, CompoundTag> entities = new HashMap<>();
        int nbtBytes;
        Page() { java.util.Arrays.fill(states, -1); }
        void put(int index, BlockState state, CompoundTag nbt) {
            states[index] = reverse.computeIfAbsent(state, s -> {
                palette.add(s);
                return palette.size() - 1;
            });
            if (nbt != null) {
                nbtBytes = Math.addExact(nbtBytes, nbt.sizeInBytes());
                if (nbtBytes > MAX_NBT / 4) throw new Refused("too much block-entity data in one page");
                entities.put(index, nbt);
            }
        }
    }

    public PlotTransfer(ServerLevel home, Path journalDirectory, Authority authority) throws IOException {
        this.home = Objects.requireNonNull(home);
        this.journal = Objects.requireNonNull(journalDirectory);
        this.authority = Objects.requireNonNull(authority);
        this.thread = Thread.currentThread();
        if (!home.getServer().isSameThread()) throw new IllegalStateException("construct on server thread");
        if (!home.dimension().location().toString().equals("hearthgrid:home")) {
            throw new IllegalArgumentException("transfer is only valid in Hearthgrid");
        }
        this.minY = home.getMinBuildHeight() + 1; // immutable bedrock
        this.maxY = home.getMaxBuildHeight();
        if (minY != -63 || maxY != 320) throw new IOException("incompatible Hearthgrid height");
        this.slices = (maxY - minY + SLICE - 1) / SLICE;
        this.pages = TILES * TILES * slices;
        if (Files.notExists(journal)) {
            Files.createDirectories(journal);
            fsyncDir(journal.getParent());
        }
        recover();
    }

    public boolean start(Plan plan) throws IOException {
        checkThread();
        if (active != null) return false;
        try {
            assertBounded(plan.from().address());
            assertBounded(plan.to().address());
        } catch (ArithmeticException | Refused e) {
            throw new IllegalArgumentException("Relocation plot is outside the safe world bounds.", e);
        }
        Path path = journal.resolve(plan.id().toString());
        if (Files.exists(path)) return false; // includes completed transaction IDs
        Files.createDirectory(path);
        fsyncDir(journal);
        Active tx = new Active(plan, path, Phase.INTENT);
        writeMeta(tx, Phase.INTENT); // no world/claims mutation before durable intent
        active = tx;                // authority.frozen() now sees worker as active
        try {
            if (!authority.reserve(plan)) {
                phase(tx, Phase.ABORT);
                finishAbort(tx);
                return false;
            }
            phase(tx, Phase.CAPTURE);
            return true;
        } catch (RuntimeException | IOException e) {
            // Intent may have reserved both plots. Never admit another relocation while ambiguous.
            stalled = true;
            throw e;
        }
    }

    /** Includes unresolved/stalled transfers; never thaw a stalled transfer. */
    public boolean isActive() { checkThread(); return active != null; }

    public boolean isBusy(Address addr) {
        checkThread();
        return active != null && (active.plan.from().address().equals(addr) || active.plan.to().address().equals(addr));
    }
    public boolean isStalled() { checkThread(); return stalled; }

    /**
     * Process one bounded batch. Call from a server tick path which still runs while Hearthgrid
     * simulation is paused. Chunk ticket and entity-manager housekeeping must continue.
     */
    public void tick() {
        checkThread();
        Active tx = active;
        if (tx == null || stalled) return;
        try {
            switch (tx.phase) {
                case INTENT -> {
                    if (!authority.reserve(tx.plan)) phase(tx, Phase.ABORT);
                    else phase(tx, Phase.CAPTURE);
                }
                case CAPTURE, APPLY, VERIFY, RESTORE, VERIFY_RESTORE -> {
                    if (!authority.frozen(tx.plan)) return;
                    if (!tx.hasTickets) tickets(tx, true);
                    if (tx.phase == Phase.CAPTURE && !tx.preflightDone) {
                        preflight(tx);
                        tx.preflightDone = true;
                    }
                    if (tx.diskChunks != null) verifySaved(tx);
                    else process(tx);
                }
                case COMMIT -> {
                    if (!authority.frozen(tx.plan)) return;
                    authority.commit(tx.plan);
                    phase(tx, Phase.DONE);
                    release(tx);
                }
                case ABORT -> finishAbort(tx);
                case DONE, ABORTED -> release(tx);
            }
        } catch (NotLoaded e) {
            // Chunk tickets become FULL asynchronously; do not generate synchronously here.
        } catch (Refused e) {
            LOG.warn("Hearthgrid relocation {} refused in {}: {}", tx.plan.id(), tx.phase, e.getMessage());
            try {
                if (tx.phase == Phase.CAPTURE) phase(tx, Phase.ABORT);
                else if (tx.phase == Phase.APPLY || tx.phase == Phase.VERIFY) phase(tx, Phase.RESTORE);
                else stall(tx, e);
            } catch (IOException journalFailure) {
                stall(tx, journalFailure);
            }
        } catch (IOException | RuntimeException e) {
            // I/O failures can leave phase durability ambiguous. Stop and retain locks/snapshots.
            stall(tx, e);
        }
    }

    private void stall(Active tx, Exception cause) {
        stalled = true;
        LOG.error("Hearthgrid relocation {} stalled in {}; retain both fences and recover on restart",
            tx.plan.id(), tx.phase, cause);
    }

    private void recover() throws IOException {
        try (DirectoryStream<Path> directories = Files.newDirectoryStream(journal)) {
            for (Path dir : directories) {
                if (!Files.isDirectory(dir)) continue;
                UUID id;
                try { id = UUID.fromString(dir.getFileName().toString()); }
                catch (IllegalArgumentException notATransaction) { continue; }
                Path file = dir.resolve("transaction.nbt");
                if (Files.notExists(file)) {
                    // Before the first durable intent, the authority has never been called.
                    continue;
                }
                CompoundTag tag = NbtIo.readCompressed(file, NbtAccounter.create(1024 * 1024));
                if (tag.getInt("format") != FORMAT || !id.equals(tag.getUUID("transaction"))
                    || tag.getInt("minY") != minY || tag.getInt("maxY") != maxY) {
                    throw new IOException("invalid relocation journal " + id);
                }
                Plan plan = new Plan(id, Kind.valueOf(tag.getString("kind")),
                    claim(tag.getCompound("from")), claim(tag.getCompound("to")));
                Phase phase = Phase.valueOf(tag.getString("phase"));
                Active tx = new Active(plan, dir, phase);
                if (phase == Phase.DONE || phase == Phase.ABORTED) {
                    if (!tag.getBoolean("released")) {
                        authority.release(plan);
                        writeMeta(tx, phase, true);
                        prunePages(tx);
                    }
                    continue;
                }
                if (active != null) throw new IOException("multiple active relocation journals");
                // A VERIFY marker means only that in-memory application finished before the crash.
                // Reapply from immutable snapshots (or restore originals) before re-verifying disk.
                if (phase == Phase.VERIFY) tx.phase = Phase.APPLY;
                if (phase == Phase.VERIFY_RESTORE) tx.phase = Phase.RESTORE;
                active = tx;
            }
        }
    }

    private static Claim claim(CompoundTag tag) {
        return new Claim(new Address(tag.getInt("x"), tag.getInt("y"), (char) tag.getInt("plot")),
            tag.hasUUID("owner") ? tag.getUUID("owner") : null, tag.getLong("epoch"));
    }
    private static CompoundTag claim(Claim claim) {
        CompoundTag tag = new CompoundTag();
        tag.putInt("x", claim.address().x());
        tag.putInt("y", claim.address().y());
        tag.putInt("plot", claim.address().plot());
        tag.putLong("epoch", claim.epoch());
        if (claim.owner() != null) tag.putUUID("owner", claim.owner());
        return tag;
    }
    private void writeMeta(Active tx, Phase next) throws IOException { writeMeta(tx, next, false); }
    private void writeMeta(Active tx, Phase next, boolean released) throws IOException {
        CompoundTag tag = new CompoundTag();
        tag.putInt("format", FORMAT);
        tag.putInt("minY", minY);
        tag.putInt("maxY", maxY);
        tag.putUUID("transaction", tx.plan.id());
        tag.putString("phase", next.name());
        tag.putBoolean("released", released);
        tag.putString("kind", tx.plan.kind().name());
        tag.put("from", claim(tx.plan.from()));
        tag.put("to", claim(tx.plan.to()));
        writeAtomically(tx.directory.resolve("transaction.nbt"), tag);
    }
    private void phase(Active tx, Phase next) throws IOException {
        writeMeta(tx, next);
        tx.phase = next;
        tx.resetCursor();
    }
    private void finishAbort(Active tx) throws IOException {
        authority.abort(tx.plan);
        phase(tx, Phase.ABORTED);
        release(tx);
    }
    private void release(Active tx) throws IOException {
        authority.release(tx.plan);
        if (tx.hasTickets) tickets(tx, false);
        writeMeta(tx, tx.phase, true);
        active = null;
        prunePages(tx);
    }
    private static void prunePages(Active tx) {
        // Terminal metadata is permanent; only delete page files, which are no longer needed.
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(tx.directory, "page-*.nbt")) {
            for (Path p : stream) Files.deleteIfExists(p);
            fsyncDir(tx.directory);
        } catch (IOException e) {
            LOG.warn("Could not prune terminal Hearthgrid relocation pages for {}.", tx.plan.id(), e);
        }
    }

    private void assertBounded(Address plot) {
        for (int x : new int[]{0, SIDE - 1}) for (int z : new int[]{0, SIDE - 1}) {
            var p = position(plot, x, minY, z);
            if (!home.getWorldBorder().isWithinBounds(p) || Math.abs((long) p.getX()) >= 29_999_984L
                    || Math.abs((long) p.getZ()) >= 29_999_984L) throw new Refused("plot crosses world border");
        }
    }

    private void tickets(Active tx, boolean add) {
        // Entity-ready chunks require level 31. The added radius gives the vanilla
        // distance manager a non-simulating FULL halo; do not set forceTicks.
        for (Address addr : new Address[]{tx.plan.from().address(), tx.plan.to().address()}) {
            BlockPos a = position(addr, 0, minY, 0), b = position(addr, SIDE - 1, maxY - 1, SIDE - 1);
            for (int x = Math.min(a.getX(), b.getX()) >> 4; x <= Math.max(a.getX(), b.getX()) >> 4; x++) {
                for (int z = Math.min(a.getZ(), b.getZ()) >> 4; z <= Math.max(a.getZ(), b.getZ()) >> 4; z++) {
                    var pos = new ChunkPos(x, z);
                    if (add) home.getChunkSource().addRegionTicket(TRANSFER_TICKET, pos, 2, tx.plan.id());
                    else home.getChunkSource().removeRegionTicket(TRANSFER_TICKET, pos, 2, tx.plan.id());
                }
            }
        }
        tx.hasTickets = add;
    }

    private void preflight(Active tx) {
        assertBounded(tx.plan.from().address());
        assertBounded(tx.plan.to().address());
        for (Address addr : new Address[]{tx.plan.from().address(), tx.plan.to().address()}) {
            BlockPos a = position(addr, 0, minY, 0), b = position(addr, SIDE - 1, maxY - 1, SIDE - 1);
            var bounds = new AABB(Math.min(a.getX(), b.getX()), minY, Math.min(a.getZ(), b.getZ()),
                Math.max(a.getX(), b.getX()) + 1, maxY, Math.max(a.getZ(), b.getZ()) + 1);
            // FULL chunks and initialized entity sections required before judging absence.
            for (int x = Math.min(a.getX(), b.getX()) >> 4; x <= Math.max(a.getX(), b.getX()) >> 4; x++) {
                for (int z = Math.min(a.getZ(), b.getZ()) >> 4; z <= Math.max(a.getZ(), b.getZ()) >> 4; z++) {
                    LevelChunk chunk = home.getChunkSource().getChunkNow(x, z);
                    if (chunk == null || !home.areEntitiesLoaded(chunk.getPos().toLong())) throw NOT_LOADED;
                    if (hasPrivateTicks(chunk.getBlockTicks(), addr) || hasPrivateTicks(chunk.getFluidTicks(), addr)) {
                        throw new Refused("pending block or fluid ticks at plot " + addr);
                    }
                }
            }
            if (!home.getEntities((Entity) null, bounds, e -> !e.isRemoved()).isEmpty()) {
                throw new Refused("plot must be empty of players and entities (including dropped items) at " + addr);
            }
        }
        if (tx.plan.kind() == Kind.MOVE && !authority.vacancyMatchesActiveTemplate(tx.plan)) {
            throw new Refused("the vacant plot is not the clean active starter template");
        }
    }
    private static boolean hasPrivateTicks(Object ticks, Address addr) {
        if (!(ticks instanceof LevelChunkTicks<?> source)) return true;
        return source.getAll().anyMatch(t -> privateAt(addr, t.pos()));
    }
    private static boolean privateAt(Address addr, BlockPos p) {
        int x = p.getX() - addr.centerX() + 63;
        int z = (p.getZ() - addr.frontZ()) * (addr.south() ? -1 : 1) - 1;
        return x >= 0 && x < SIDE && z >= 5 && z <= 117 && p.getY() > -64;
    }

    private static BlockPos position(Address addr, int x, int y, int z) {
        return new BlockPos(Math.addExact(addr.centerX(), x - 63), y,
            Math.addExact(addr.frontZ(), (1 + z) * (addr.south() ? -1 : 1)));
    }

    private static boolean excluded(int z) {
        // This is Layout.inward() <= 5 || >= 119 with z = inward - 1.
        // Preserve complete front/rear strips (address landing, footpaths and portal),
        // not merely the frame; walls and bedrock are outside the volume altogether.
        return z < 5 || z > 117;
    }

    private void process(Active tx) throws IOException {
        boolean capture = tx.phase == Phase.CAPTURE;
        boolean restoring = tx.phase == Phase.RESTORE || tx.phase == Phase.VERIFY_RESTORE;
        boolean verify = tx.phase == Phase.VERIFY || tx.phase == Phase.VERIFY_RESTORE;
        Address[] addrs = {tx.plan.from().address(), tx.plan.to().address()};
        int sourceSide = capture || restoring ? tx.side : 1 - tx.side;
        boolean mirror = addrs[sourceSide].south() != addrs[tx.side].south();
        if (tx.data == null) tx.data = capture ? new Page() : readPage(tx, sourceSide, tx.page);
        int upper = Math.min(PAGE, tx.offset + BATCH);
        while (tx.offset < upper) {
            int i = tx.offset;
            int slice = tx.page % slices, tz = tx.page / slices % TILES, tx0 = tx.page / (TILES * slices);
            int x = tx0 * TILE + i % TILE, z = tz * TILE + (i / TILE) % TILE, y = minY + slice * SLICE + i / (TILE * TILE);
            boolean skip = y >= maxY || excluded(z);
            if (skip) {
                if (!capture && tx.data.states[i] != -1) throw new IOException("page contains protected cell");
            } else {
                BlockPos pos = position(addrs[tx.side], x, y, z);
                LevelChunk chunk = home.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
                if (chunk == null) throw NOT_LOADED;
                if (capture) {
                    BlockState state = chunk.getBlockState(pos);
                    validateState(state);
                    CompoundTag nbt = captureEntity(chunk, pos, state);
                    if (mirror) throw new AssertionError("capture orientation invariant");
                    if (addrs[0].south() != addrs[1].south()) {
                        BlockState mirrored = state.mirror(Mirror.LEFT_RIGHT);
                        if (mirrored.mirror(Mirror.LEFT_RIGHT) != state) {
                            throw new Refused("block cannot mirror invertibly at " + pos);
                        }
                        // Hanging signs/banners/skulls can contain orientation-bearing external data.
                        if (nbt != null && nbt.contains("front_text") && !allowedSignText(nbt)) {
                            throw new Refused("player/command-linked sign at " + pos);
                        }
                    }
                    tx.data.put(i, state, nbt);
                } else {
                    if (tx.data.states[i] < 0) throw new IOException("page omits private cell");
                    BlockState desired = tx.data.palette.get(tx.data.states[i]);
                    if (mirror) desired = desired.mirror(Mirror.LEFT_RIGHT);
                    CompoundTag desiredNbt = tx.data.entities.get(i);
                    if (desiredNbt != null) {
                        desiredNbt = desiredNbt.copy();
                        desiredNbt.putInt("x", pos.getX());
                        desiredNbt.putInt("y", pos.getY());
                        desiredNbt.putInt("z", pos.getZ());
                    }
                    if (verify) {
                        if (chunk.getBlockState(pos) != desired
                            || !Objects.equals(captureEntity(chunk, pos, desired), desiredNbt)) {
                            throw new Refused("post-copy state or payload differs at " + pos);
                        }
                    } else {
                        replace(chunk, pos, desired, desiredNbt);
                    }
                }
            }
            tx.offset++;
        }
        if (tx.offset < PAGE) return;
        if (capture) writePage(tx, tx.side, tx.page);
        tx.data = null;
        tx.offset = 0;
        if (++tx.page < pages) return;
        tx.page = 0;
        if (tx.side++ == 0) return;
        switch (tx.phase) {
            case CAPTURE -> phase(tx, Phase.APPLY); // all page files and metadata durable before writes
            case APPLY -> phase(tx, Phase.VERIFY);
            case VERIFY -> beginSavedVerification(tx);
            case RESTORE -> phase(tx, Phase.VERIFY_RESTORE);
            case VERIFY_RESTORE -> beginSavedVerification(tx);
            default -> throw new IllegalStateException("unexpected transfer stage");
        }
    }

    private static void validateState(BlockState state) {
        var id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (!id.getNamespace().equals("minecraft") && !id.toString().equals("projecte:transmutation_table")) {
            throw new Refused("no transfer adapter for modded block " + id);
        }
        if (!state.getFluidState().isEmpty() || id.getPath().equals("moving_piston")
                || id.getPath().equals("piston_head") || id.getPath().equals("nether_portal")
                || id.getPath().equals("end_portal") || id.getPath().equals("end_gateway")
                || id.getPath().equals("respawn_anchor") || id.getPath().equals("fire")
                || id.getPath().equals("soul_fire") || id.getPath().equals("tnt")) {
            throw new Refused("unportable active block " + id);
        }
    }
    private CompoundTag captureEntity(LevelChunk chunk, BlockPos pos, BlockState state) {
        BlockEntity be = chunk.getBlockEntity(pos);
        if (be == null) {
            if (state.hasBlockEntity()) throw new Refused("block entity missing at " + pos);
            return null;
        }
        var id = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType()).toString();
        if (!STOCK_PORTABLE_BES.contains(id)) throw new Refused("no block-entity transfer adapter for " + id);
        CompoundTag nbt = be.saveWithFullMetadata(home.registryAccess());
        if (nbt.contains("NeoForgeData") || nbt.contains("neoforge:attachments")
                || nbt.contains("ForgeData") || nbt.contains("ForgeCaps")) {
            throw new Refused("block entity has unattested external capability/attachment data: " + id);
        }
        return nbt;
    }
    private static boolean allowedSignText(CompoundTag nbt) {
        String text = nbt.toString();
        return !text.contains("clickEvent") && !text.contains("click_event") && !text.contains("run_command");
    }
    private void replace(LevelChunk chunk, BlockPos pos, BlockState state, CompoundTag nbt) {
        BlockState old = chunk.getBlockState(pos);
        if (old != state) {
            // Vanilla container onRemove may spill, even with SUPPRESS_DROPS. Detach the
            // already-snapshotted inventory first; never call onRemove with a live inventory.
            if (old.hasBlockEntity()) chunk.removeBlockEntity(pos);
            if (!home.setBlock(pos, state, QUIET) || chunk.getBlockState(pos) != state) {
                throw new Refused("world rejected block replacement at " + pos);
            }
        }
        if (nbt != null) {
            BlockEntity be = chunk.getBlockEntity(pos);
            if (be == null) throw new Refused("world did not create a block entity at " + pos);
            be.loadWithComponents(nbt, home.registryAccess());
        }
        if (old != state || nbt != null) chunk.setUnsaved(true);
    }
    private void beginSavedVerification(Active tx) throws IOException {
        if (home.noSave) throw new Refused("world saving is disabled");
        home.getChunkSource().save(true);
        var dimensionDirectory = DimensionType.getStorageFolder(home.dimension(),
            home.getServer().getWorldPath(LevelResource.ROOT));
        // The chunk IO worker flushes open region file contents. Ensure creation of
        // region directory entries is also durable before committing separate claim data.
        fsyncDir(dimensionDirectory.resolve("region"));
        fsyncDir(dimensionDirectory);
        var covered = new LinkedHashSet<ChunkPos>();
        for (Address addr : new Address[]{tx.plan.from().address(), tx.plan.to().address()}) {
            BlockPos a = position(addr, 0, minY, 5), b = position(addr, SIDE - 1, maxY - 1, 117);
            for (int x = Math.min(a.getX(), b.getX()) >> 4; x <= Math.max(a.getX(), b.getX()) >> 4; x++) {
                for (int z = Math.min(a.getZ(), b.getZ()) >> 4; z <= Math.max(a.getZ(), b.getZ()) >> 4; z++) {
                    covered.add(new ChunkPos(x, z));
                }
            }
        }
        tx.diskChunks = List.copyOf(covered);
    }
    private void verifySaved(Active tx) throws IOException {
        if (tx.diskIndex >= tx.diskChunks.size()) {
            phase(tx, tx.phase == Phase.VERIFY ? Phase.COMMIT : Phase.ABORT);
            return;
        }
        var pos = tx.diskChunks.get(tx.diskIndex);
        if (tx.diskRead == null) {
            LevelChunk chunk = home.getChunkSource().getChunkNow(pos.x, pos.z);
            if (chunk == null) throw NOT_LOADED;
            tx.diskExpected = ChunkSerializer.write(home, chunk);
            tx.diskRead = home.getChunkSource().chunkMap.read(pos);
            return;
        }
        if (!tx.diskRead.isDone()) return;
        var persisted = tx.diskRead.join().orElseThrow(() -> new Refused("missing saved chunk " + pos));
        if (!savedBlocks(persisted).equals(savedBlocks(tx.diskExpected))
            || !savedEntities(persisted).equals(savedEntities(tx.diskExpected))) {
            throw new Refused("disk readback differs for chunk " + pos);
        }
        tx.diskExpected = null;
        tx.diskRead = null;
        tx.diskIndex++;
    }
    private static Map<Byte, CompoundTag> savedBlocks(CompoundTag saved) throws IOException {
        var byY = new HashMap<Byte, CompoundTag>();
        var sections = saved.getList("sections", Tag.TAG_COMPOUND);
        for (int i = 0; i < sections.size(); i++) {
            CompoundTag section = sections.getCompound(i);
            if (section.contains("block_states", Tag.TAG_COMPOUND)
                && byY.put(section.getByte("Y"), section.getCompound("block_states")) != null) {
                throw new IOException("duplicate block section");
            }
        }
        if (byY.isEmpty()) throw new IOException("saved chunk has no block sections");
        return byY;
    }
    private static Map<BlockPos, CompoundTag> savedEntities(CompoundTag saved) throws IOException {
        var byPos = new HashMap<BlockPos, CompoundTag>();
        var entities = saved.getList("block_entities", Tag.TAG_COMPOUND);
        for (int i = 0; i < entities.size(); i++) {
            CompoundTag be = entities.getCompound(i);
            var pos = new BlockPos(be.getInt("x"), be.getInt("y"), be.getInt("z"));
            if (byPos.put(pos, be) != null) throw new IOException("duplicate saved block entity");
        }
        return byPos;
    }

    private static Path pageFile(Active tx, int side, int page) {
        return tx.directory.resolve("page-" + side + "-" + page + ".nbt");
    }
    private void writePage(Active tx, int side, int page) throws IOException {
        CompoundTag tag = new CompoundTag();
        tag.putInt("side", side);
        tag.putInt("page", page);
        tag.putIntArray("states", tx.data.states);
        ListTag palette = new ListTag();
        for (BlockState state : tx.data.palette) palette.add(NbtUtils.writeBlockState(state));
        tag.put("palette", palette);
        ListTag data = new ListTag();
        for (var entry : tx.data.entities.entrySet()) {
            CompoundTag value = new CompoundTag();
            value.putInt("i", entry.getKey());
            value.put("n", entry.getValue());
            data.add(value);
        }
        tag.put("blockEntities", data);
        writeAtomically(pageFile(tx, side, page), tag);
    }
    private Page readPage(Active tx, int side, int page) throws IOException {
        var tag = NbtIo.readCompressed(pageFile(tx, side, page), NbtAccounter.create(MAX_NBT));
        var ids = tag.getIntArray("states");
        if (ids.length != PAGE || tag.getInt("side") != side || tag.getInt("page") != page) {
            throw new IOException("invalid relocation page " + page);
        }
        Page data = new Page();
        var blockRegistry = home.registryAccess().lookupOrThrow(Registries.BLOCK);
        var palette = tag.getList("palette", Tag.TAG_COMPOUND);
        for (int i = 0; i < palette.size(); i++) {
            var encoded = palette.getCompound(i);
            var decoded = NbtUtils.readBlockState(blockRegistry, encoded);
            if (!encoded.equals(NbtUtils.writeBlockState(decoded))) throw new IOException("unknown block state in journal");
            data.palette.add(decoded);
        }
        for (int i = 0; i < PAGE; i++) {
            if (ids[i] < -1 || ids[i] >= data.palette.size()) throw new IOException("palette index outside page");
            data.states[i] = ids[i];
        }
        ListTag entities = tag.getList("blockEntities", Tag.TAG_COMPOUND);
        for (int i = 0; i < entities.size(); i++) {
            var e = entities.getCompound(i);
            int at = e.getInt("i");
            if (at < 0 || at >= PAGE || ids[at] < 0
                    || !data.palette.get(ids[at]).hasBlockEntity() || !e.contains("n", Tag.TAG_COMPOUND)
                    || data.entities.put(at, e.getCompound("n")) != null) {
                throw new IOException("invalid block entity entry");
            }
        }
        for (int i = 0; i < PAGE; i++) {
            if (ids[i] >= 0 && data.palette.get(ids[i]).hasBlockEntity() != data.entities.containsKey(i)) {
                throw new IOException("incomplete block entity page");
            }
        }
        return data;
    }

    private static void writeAtomically(Path target, CompoundTag tag) throws IOException {
        Path parent = target.getParent();
        Path temp = Files.createTempFile(parent, ".relocation-", ".tmp");
        try {
            NbtIo.writeCompressed(tag, temp);
            try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            fsyncDir(parent);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
    private static void fsyncDir(Path directory) throws IOException {
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
    }
    private void checkThread() {
        if (Thread.currentThread() != thread) throw new IllegalStateException("relocation must run on server thread");
    }
}
