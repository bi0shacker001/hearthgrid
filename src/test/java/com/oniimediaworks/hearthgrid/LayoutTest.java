package com.oniimediaworks.hearthgrid;

import static com.oniimediaworks.hearthgrid.Layout.*;

public final class LayoutTest {
    private static void require(boolean condition, String context) {
        if (!condition) throw new AssertionError(context);
    }
    public static void main(String[] args) {
        require(WIDTH == 400 && DEPTH == 288 && COURT_DEPTH == 18, "pitch or courtyard");
        require(X1 - X0 + 1 == 388 && SOUTH - NORTH + 1 == 278, "outer envelope");
        require(roadChunk(0, 0) && roadChunk(-25, -18) && !roadChunk(-24, -17), "road grid");
        for (int i = 0; i < 16; ++i) for (int j = 0; j < 16; ++j) {
            require(pavement(i, j) == (i >= 4 && i <= 11 || j >= 4 && j <= 11), "origin intersection");
        }
        int[] coordinates = {-1000, -2, -1, 0, 1, 2, 1000};
        for (int nx : coordinates) for (int ny : coordinates) for (char id = 'a'; id <= 'f'; id++) {
            var address = new Address(nx, ny, id);
            int x = address.centerX(), z = address.frontZ(), sign = address.south() ? -1 : 1;
            var front = cell(x, z);
            require(front.address().equals(address) && front.door(), "front " + address);
            require(cell(x, z + sign * 129).door(), "rear " + address);
            require(!pavement(x, z - sign) && pavement(x, z - sign * 2), "front verge " + address);
            require(cell(x, z + sign * 130).inCourt(), "courtyard " + address);
            int bx = nx * WIDTH;
            require(!pavement(bx + X0 - 1, z) && !pavement(bx + X0 - 2, z)
                && pavement(bx + X0 - 3, z), "west verge");
            require(!pavement(bx + X1 + 1, z) && !pavement(bx + X1 + 2, z)
                && pavement(bx + X1 + 3, z), "east verge");
            require(cell(bx + X0 + SHARED_STEP, z + sign * 10).sideWall(), "shared wall");
        }
        for (int x = -5; x < WIDTH + 16; x++) for (int z = -5; z < DEPTH + 16; z++) {
            var c = cell(x, z);
            require(!(pavement(x, z) && (c.inPlots() || c.inCourt())), "pavement overlaps build");
            require(c.inCourt() == cell(x, NORTH + SOUTH - z).inCourt(), "court mirror");
            require(c.fixtureWall() == cell(x, NORTH + SOUTH - z).fixtureWall(), "wall mirror");
        }
        System.out.println("Hearthgrid layout: origins, negative addresses, symmetry, road widths, doors and court passed.");
    }
}
