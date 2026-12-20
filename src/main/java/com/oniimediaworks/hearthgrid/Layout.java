package com.oniimediaworks.hearthgrid;

/** The only source of coordinate policy. No generation state or neighboring-chunk reads. */
public final class Layout {
    public static final int CHUNK = 16, WIDTH = 25 * CHUNK, DEPTH = 18 * CHUNK;
    public static final int PLOT = 130, SHARED_STEP = PLOT - 1;
    public static final int X0 = 14, X1 = X0 + 2 * SHARED_STEP + PLOT - 1;
    public static final int NORTH = 13, SOUTH = DEPTH + 2;
    public static final int NORTH_REAR = NORTH + PLOT - 1, SOUTH_REAR = SOUTH - PLOT + 1;
    public static final int COURT_DEPTH = SOUTH_REAR - NORTH_REAR - 1;
    private Layout() {}

    public record Address(int x, int y, char plot) {
        public Address {
            if (plot < 'a' || plot > 'f') throw new IllegalArgumentException("Plot must be a–f");
        }
        public int column() { return (plot - 'a') % 3; }
        public boolean south() { return plot >= 'd'; }
        public int centerX() { return Math.addExact(Math.multiplyExact(x, WIDTH), X0 + column() * SHARED_STEP + 64); }
        public int frontZ() { return Math.addExact(Math.multiplyExact(y, DEPTH), south() ? SOUTH : NORTH); }
        @Override public String toString() { return x + "," + y + "," + plot; }
    }
    public record Cell(int nx, int ny, int x, int z) {
        public boolean inX() { return x >= X0 && x <= X1; }
        public boolean inZ() { return z >= NORTH && z <= SOUTH; }
        public boolean inCourt() { return inX() && z > NORTH_REAR && z < SOUTH_REAR; }
        public boolean courtWall() { return inCourt() && (x == X0 || x == X1); }
        public boolean inPlots() { return inX() && inZ() && !inCourt(); }
        public boolean south() { return z >= SOUTH_REAR; }
        public int column() { return Math.min(2, Math.floorDiv(x - X0, SHARED_STEP)); }
        public int center() { return X0 + column() * SHARED_STEP + 64; }
        public int dx() { return x - center(); }
        /** Distance inward from the front wall; mirror south without rotating addresses. */
        public int inward() { return south() ? SOUTH - z : z - NORTH; }
        public boolean sideWall() { return x == X1 || Math.floorMod(x - X0, SHARED_STEP) == 0; }
        public boolean fixtureWall() { return courtWall() || inPlots() && (sideWall() || inward() == 0 || inward() == PLOT - 1); }
        public boolean door() { return inPlots() && (inward() == 0 || inward() == PLOT - 1) && dx() == 0; }
        public Address address() {
            if (!inPlots()) throw new IllegalStateException("Not a plot");
            return new Address(nx, ny, (char) ('a' + column() + (south() ? 3 : 0)));
        }
    }
    public static Cell cell(int blockX, int blockZ) {
        int x = blockX - X0, z = blockZ - NORTH;
        return new Cell(Math.floorDiv(x, WIDTH), Math.floorDiv(z, DEPTH),
            Math.floorMod(x, WIDTH) + X0, Math.floorMod(z, DEPTH) + NORTH);
    }
    private static boolean centerRoad(int block, int pitch) {
        int v = Math.floorMod(block, pitch);
        return v >= 4 && v <= 11;
    }
    public static boolean pavement(int x, int z) { return centerRoad(x, WIDTH) || centerRoad(z, DEPTH); }
    public static boolean roadChunk(int cx, int cz) {
        return Math.floorMod(cx, WIDTH / CHUNK) == 0 || Math.floorMod(cz, DEPTH / CHUNK) == 0;
    }
}
