package com.oniimediaworks.hearthgrid;

import com.oniimediaworks.hearthgrid.Layout.Address;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Server-thread request/consent policy. No Minecraft state is mutated here.
 * The transaction adapter must durably reserve, transfer, and recover before this can go live.
 */
public final class RelocationRequests {
    public enum Kind { MOVE, SWAP }
    public enum Failure {
        NOT_OWNER, NO_DESTINATION, SAME_PLOT, OCCUPIED, RECIPIENT_MISMATCH,
        PENDING_REQUEST, REQUEST_LIMIT, NOT_FOUND, EXPIRED, NOT_AUTHORIZED, STALE, BUSY
    }

    public static final class Refusal extends RuntimeException {
        private final Failure failure;
        private Refusal(Failure failure) {
            super(failure.name());
            this.failure = failure;
        }
        public Failure failure() { return failure; }
    }

    /** Vacancy is nullable owner. Epoch must never repeat, including after vacancy or restoration. */
    public record Claim(Address address, UUID owner, long epoch) {
        public Claim { Objects.requireNonNull(address); }
    }

    /** Authenticated participants approved these exact address snapshots. This is not a reservation. */
    public record Plan(UUID id, Kind kind, Claim from, Claim to) {
        public Plan {
            Objects.requireNonNull(id);
            Objects.requireNonNull(kind);
            Objects.requireNonNull(from);
            Objects.requireNonNull(to);
            Objects.requireNonNull(from.owner());
            if (from.address().equals(to.address())
                    || (kind == Kind.MOVE && to.owner() != null)
                    || (kind == Kind.SWAP && (to.owner() == null || from.owner().equals(to.owner())))) {
                throw new IllegalArgumentException("Invalid relocation plan");
            }
        }
        public UUID approver() { return kind == Kind.MOVE ? from.owner() : to.owner(); }
    }

    public interface Claims {
        /** Return the one canonical home for this UUID, if it has one. */
        Optional<Address> home(UUID owner);
        /** Return empty for illegal, out-of-border, or otherwise unavailable plots. */
        Optional<Claim> claim(Address address);
    }

    public interface Transactions {
        /**
         * Under the authoritative claim/world lock, recheck both snapshots, both homes,
         * bounds, vacancy for a move, and absence of in-flight conflicts. Only if valid,
         * consume the idempotency key (plan id) and durably reserve both plots before any
         * asynchronous work. False means no side effects. True means a durable reservation,
         * not completed relocation. A throw may be ambiguous: recover by transaction id,
         * never blindly retry. Do not accept a stdlib Plan as a public/network authorization.
         */
        boolean validateAndBegin(Plan plan);
    }

    private record Pending(Plan plan, long createdNanos) { }
    private static final int LIMIT = 1024;
    private final Thread serverThread = Thread.currentThread();
    private final Claims claims;
    private final Transactions transactions;
    private final LongSupplier nanos;
    private final long ttlNanos;
    private final Map<UUID, Pending> pending = new HashMap<>();
    private final Map<UUID, UUID> outgoing = new HashMap<>();

    public RelocationRequests(Claims claims, Transactions transactions) {
        this(claims, transactions, System::nanoTime, Duration.ofMinutes(5));
    }

    RelocationRequests(Claims claims, Transactions transactions, LongSupplier nanos, Duration ttl) {
        this.claims = Objects.requireNonNull(claims);
        this.transactions = Objects.requireNonNull(transactions);
        this.nanos = Objects.requireNonNull(nanos);
        this.ttlNanos = ttl.toNanos();
        if (ttlNanos <= 0) throw new IllegalArgumentException("Nonpositive expiry");
    }

    /** Authenticated player requests a particular vacant address, then confirms with accept. */
    public Plan requestMove(UUID actor, Address destination) {
        return submit(actor, null, destination, Kind.MOVE);
    }

    /** Authenticated actor consents on submission; the CURRENT identified recipient must accept. */
    public Plan requestSwap(UUID actor, UUID recipient) {
        checkThread();
        Objects.requireNonNull(actor);
        Objects.requireNonNull(recipient);
        if (actor.equals(recipient)) throw new Refusal(Failure.SAME_PLOT);
        Address to = claims.home(recipient).orElseThrow(() -> new Refusal(Failure.NO_DESTINATION));
        return submit(actor, recipient, to, Kind.SWAP);
    }

    private Plan submit(UUID actor, UUID recipient, Address destination, Kind kind) {
        checkThread();
        Objects.requireNonNull(actor);
        Objects.requireNonNull(destination);
        long now = nanos.getAsLong();
        purgeExpired(now);
        if (outgoing.containsKey(actor)) throw new Refusal(Failure.PENDING_REQUEST);
        if (pending.size() >= LIMIT) throw new Refusal(Failure.REQUEST_LIMIT);
        Address address = claims.home(actor).orElseThrow(() -> new Refusal(Failure.NOT_OWNER));
        Claim from = claims.claim(address).filter(c -> c.address().equals(address) && actor.equals(c.owner()))
                .orElseThrow(() -> new Refusal(Failure.NOT_OWNER));
        if (address.equals(destination)) throw new Refusal(Failure.SAME_PLOT);
        Claim to = claims.claim(destination).filter(c -> c.address().equals(destination))
                .orElseThrow(() -> new Refusal(Failure.NO_DESTINATION));
        if (!Objects.equals(to.owner(), recipient)) {
            throw new Refusal(kind == Kind.MOVE ? Failure.OCCUPIED : Failure.RECIPIENT_MISMATCH);
        }
        UUID id;
        do { id = UUID.randomUUID(); } while (pending.containsKey(id));
        Plan plan = new Plan(id, kind, from, to);
        pending.put(id, new Pending(plan, now));
        outgoing.put(actor, id);
        return plan;
    }

    /**
     * Execute consent only from the authenticated second party (or self-confirm a move).
     * Consumes the request before calling the adapter, so replay and ambiguous failures
     * cannot execute twice. A new request requires consent again.
     */
    public UUID accept(UUID actor, UUID id) {
        checkThread();
        Objects.requireNonNull(actor);
        Pending p = find(id);
        Plan plan = p.plan();
        if (!actor.equals(plan.approver())) throw new Refusal(Failure.NOT_AUTHORIZED);
        remove(plan);
        if (!stillCurrent(plan.from()) || !stillCurrent(plan.to())) throw new Refusal(Failure.STALE);
        if (!transactions.validateAndBegin(plan)) throw new Refusal(Failure.BUSY);
        return plan.id();
    }

    public void cancel(UUID actor, UUID id) {
        checkThread();
        Objects.requireNonNull(actor);
        Plan plan = find(id).plan();
        if (!actor.equals(plan.from().owner()) && !actor.equals(plan.approver())) {
            throw new Refusal(Failure.NOT_AUTHORIZED);
        }
        remove(plan);
    }

    private boolean stillCurrent(Claim expected) {
        if (claims.claim(expected.address()).filter(expected::equals).isEmpty()) return false;
        return expected.owner() == null
                || claims.home(expected.owner()).filter(expected.address()::equals).isPresent();
    }

    private Pending find(UUID id) {
        Objects.requireNonNull(id);
        var request = pending.get(id);
        if (request == null) throw new Refusal(Failure.NOT_FOUND);
        if (expired(request, nanos.getAsLong())) {
            remove(request.plan());
            throw new Refusal(Failure.EXPIRED);
        }
        return request;
    }

    private void remove(Plan plan) {
        pending.remove(plan.id());
        outgoing.remove(plan.from().owner(), plan.id());
    }

    private boolean expired(Pending p, long now) { return now - p.createdNanos() >= ttlNanos; }

    private void purgeExpired(long now) {
        pending.values().removeIf(p -> {
            if (!expired(p, now)) return false;
            outgoing.remove(p.plan().from().owner(), p.plan().id());
            return true;
        });
    }

    private void checkThread() {
        if (Thread.currentThread() != serverThread) throw new IllegalStateException("Use the server thread");
    }
}
