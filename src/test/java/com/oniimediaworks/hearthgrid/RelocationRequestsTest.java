package com.oniimediaworks.hearthgrid;

import com.oniimediaworks.hearthgrid.Layout.Address;
import static com.oniimediaworks.hearthgrid.RelocationRequests.Failure.*;
import java.time.Duration;
import java.util.HashMap;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

public final class RelocationRequestsTest {
    static final UUID A = new UUID(0, 1), B = new UUID(0, 2), STRANGER = new UUID(0, 3);
    static final Address A_HOME = new Address(0, 0, 'a'), B_HOME = new Address(-1, 0, 'd'),
            EMPTY = new Address(0, -1, 'e'), OTHER = new Address(0, -1, 'f');
    static final class Harness implements RelocationRequests.Claims, RelocationRequests.Transactions {
        final HashMap<UUID, Address> homes = new HashMap<>();
        final HashMap<Address, RelocationRequests.Claim> claims = new HashMap<>();
        final AtomicLong clock = new AtomicLong();
        final RelocationRequests requests = new RelocationRequests(this, this, clock::get, Duration.ofNanos(10));
        int calls;
        boolean busy, throwsAfterBegin;
        long epoch;

        Harness() {
            change(A_HOME, A);
            change(B_HOME, B);
            change(EMPTY, null);
            change(OTHER, null);
        }
        void change(Address p, UUID owner) {
            var prior = claims.put(p, new RelocationRequests.Claim(p, owner, ++epoch));
            if (prior != null && prior.owner() != null) homes.remove(prior.owner(), p);
            if (owner != null) homes.put(owner, p);
        }
        public Optional<Address> home(UUID owner) { return Optional.ofNullable(homes.get(owner)); }
        public Optional<RelocationRequests.Claim> claim(Address address) { return Optional.ofNullable(claims.get(address)); }
        public boolean validateAndBegin(RelocationRequests.Plan p) {
            calls++;
            check(claims.get(p.from().address()).equals(p.from()) && claims.get(p.to().address()).equals(p.to()),
                    "authoritative preflight saw stale epochs");
            if (throwsAfterBegin) throw new IllegalStateException("ambiguous transaction");
            return !busy;
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void refusal(RelocationRequests.Failure failure, Runnable op) {
        try { op.run(); } catch (RelocationRequests.Refusal e) {
            check(e.failure() == failure, "expected " + failure + " got " + e.failure());
            return;
        }
        throw new AssertionError("expected " + failure);
    }

    public static void main(String[] args) {
        var h = new Harness();
        refusal(OCCUPIED, () -> h.requests.requestMove(A, B_HOME));
        refusal(NOT_OWNER, () -> h.requests.requestMove(STRANGER, EMPTY));
        refusal(NO_DESTINATION, () -> h.requests.requestMove(A, new Address(Integer.MAX_VALUE, 0, 'a')));
        var move = h.requests.requestMove(A, EMPTY);
        refusal(PENDING_REQUEST, () -> h.requests.requestMove(A, OTHER));
        refusal(NOT_AUTHORIZED, () -> h.requests.accept(B, move.id()));
        check(h.requests.accept(A, move.id()).equals(move.id()), "move accepted");
        refusal(NOT_FOUND, () -> h.requests.accept(A, move.id()));
        check(h.calls == 1, "execute at most once");

        var swap = h.requests.requestSwap(A, B);
        refusal(NOT_AUTHORIZED, () -> h.requests.accept(A, swap.id()));
        refusal(NOT_AUTHORIZED, () -> h.requests.cancel(STRANGER, swap.id()));
        h.requests.accept(B, swap.id());
        check(h.calls == 2, "recipient consent commits exactly once");

        var staleMove = h.requests.requestMove(A, EMPTY);
        h.change(EMPTY, STRANGER);
        h.change(EMPTY, null);
        refusal(STALE, () -> h.requests.accept(A, staleMove.id()));
        check(h.calls == 2, "vacant->occupied->vacant must invalidate");
        var staleSwap = h.requests.requestSwap(A, B);
        h.change(B_HOME, STRANGER);
        refusal(STALE, () -> h.requests.accept(B, staleSwap.id()));
        h.change(B_HOME, B);

        var staleSource = h.requests.requestMove(A, EMPTY);
        h.change(A_HOME, null);
        h.change(OTHER, A);
        refusal(STALE, () -> h.requests.accept(A, staleSource.id()));
        h.change(OTHER, null);
        h.change(A_HOME, A);

        var expires = h.requests.requestSwap(A, B);
        h.clock.set(10);
        refusal(EXPIRED, () -> h.requests.accept(B, expires.id()));
        var cancel = h.requests.requestSwap(A, B);
        h.requests.cancel(B, cancel.id());
        refusal(NOT_FOUND, () -> h.requests.accept(B, cancel.id()));

        h.busy = true;
        var busy = h.requests.requestMove(A, EMPTY);
        refusal(BUSY, () -> h.requests.accept(A, busy.id()));
        refusal(NOT_FOUND, () -> h.requests.accept(A, busy.id()));
        h.throwsAfterBegin = true;
        var ambiguous = h.requests.requestMove(A, EMPTY);
        try {
            h.requests.accept(A, ambiguous.id());
            throw new AssertionError("expected adapter failure");
        } catch (IllegalStateException ex) {
            check("ambiguous transaction".equals(ex.getMessage()), "incorrect exception");
        }
        refusal(NOT_FOUND, () -> h.requests.accept(A, ambiguous.id()));

        var priorSession = h.requests.requestMove(A, EMPTY);
        var restarted = new RelocationRequests(h, h);
        refusal(NOT_FOUND, () -> restarted.accept(A, priorSession.id()));
        check(h.calls == 4, "only eligible confirmations reached the adapter");
        System.out.println("Hearthgrid relocation consent: move, mutual swap, ABA, stale homes, expiry, replay, and ambiguous failure passed.");
    }
}
