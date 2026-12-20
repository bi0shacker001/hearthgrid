package com.oniimediaworks.hearthgrid;

public final class TemplateGeometryTest {
    public static void main(String[] args) {
        for (int nx : new int[]{-100, -1, 0, 1, 100}) {
            for (int ny : new int[]{-100, -1, 0, 1, 100}) {
                for (char plot = 'a'; plot <= 'f'; ++plot) {
                    var address = new Layout.Address(nx, ny, plot);
                    for (int x : new int[]{-63, 0, 64}) for (int y : new int[]{0, 63})
                        for (int depth : new int[]{6, 42, 118}) {
                            var dest = TemplateGeometry.destination(address, x, y, depth);
                            var cell = Layout.cell(dest.x(), dest.z());
                            if (!cell.inPlots() || cell.fixtureWall() || !cell.address().equals(address)
                                    || cell.inward() != depth || cell.dx() != x || dest.y() != 36 + y)
                                throw new AssertionError(address + " incorrectly maps " + dest);
                        }
                }
            }
        }
        expectInvalid(-64, 0, 30);
        expectInvalid(65, 0, 30);
        expectInvalid(0, -1, 30);
        expectInvalid(0, 64, 30);
        expectInvalid(0, 0, 5);
        expectInvalid(0, 0, 119);
        System.out.println("Template geometry passed: qualification of bounds, mirrored rows, and negative addresses.");
    }

    private static void expectInvalid(int x, int y, int depth) {
        try { TemplateGeometry.destination(new Layout.Address(0, 0, 'a'), x, y, depth); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("Unsafe coordinate accepted");
    }
}
