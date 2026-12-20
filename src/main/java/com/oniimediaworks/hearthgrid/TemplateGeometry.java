package com.oniimediaworks.hearthgrid;

final class TemplateGeometry {
    static final int SURFACE = 36;
    private TemplateGeometry() {}

    record Point(int x, int y, int z) {}

    static boolean payloadDepth(int depth) { return depth >= 6 && depth <= 118; }

    static Point destination(Layout.Address address, int relativeX, int relativeY, int depth) {
        if (relativeX < -63 || relativeX > 64 || relativeY < 0 || relativeY >= 64 || !payloadDepth(depth))
            throw new IllegalArgumentException("Out-of-plot template coordinate");
        return new Point(Math.addExact(address.centerX(), relativeX), SURFACE + relativeY,
                Math.addExact(address.frontZ(), address.south() ? -depth : depth));
    }
}
