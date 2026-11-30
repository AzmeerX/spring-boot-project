package com.raahi.dispatch.domain;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Turns a search circle into the set of geohash cells that must be queried.
 *
 * <p>The cells are derived from the <em>bounding box</em> of the circle, not
 * from its centre cell. That single decision is what covers neighbouring cells
 * and the boundary cases: a driver standing 5 m outside the centre cell but
 * well inside the radius is still in the candidate set, because the box
 * includes its cell.</p>
 *
 * <p>Enumeration is done on integer grid indices (row/column), not by stepping
 * floating-point degrees, so cells at box edges are never skipped because of
 * accumulated rounding. Longitudes wrap at the antimeridian: a box that crosses
 * ±180 produces cells on both sides instead of an empty result.</p>
 *
 * <p>Cost is explicit: one index query per cell, so {@code rows x columns}
 * queries. The caller passes a cell budget and this method returns {@code null}
 * when the area would exceed it; it never silently changes precision, because
 * the stored cell and the queried cell must use the same configured precision.
 * The caller turns {@code null} into a bounded error (see
 * {@code NearbyDriverService}) rather than scanning the table.
 */
public final class GeoGrid {

    private GeoGrid() {
    }

    /**
     * @return the cells covering the search area, or {@code null} when the area
     *         would need more than {@code maxCells} cells at this precision
     */
    public static Set<String> cellsCovering(GeoPoint center, double radiusKm, int precision, int maxCells) {
        Geo.BoundingBox box = Geo.boundingBox(center, radiusKm);

        double cellHeight = Geohash.cellHeightDegrees(precision);
        double cellWidth = Geohash.cellWidthDegrees(precision);
        int rows = Geohash.rowCount(precision);
        int columns = Geohash.columnCount(precision);

        int firstRow = clamp((int) Math.floor((box.getMinLatitude() + 90d) / cellHeight), 0, rows - 1);
        int lastRow = clamp((int) Math.floor((box.getMaxLatitude() + 90d) / cellHeight), 0, rows - 1);

        int firstColumn = (int) Math.floor((box.getMinLongitude() + 180d) / cellWidth);
        int lastColumn = (int) Math.floor((box.getMaxLongitude() + 180d) / cellWidth);

        long columnSpan = (long) lastColumn - firstColumn + 1;
        if (columnSpan > columns) {
            columnSpan = columns; // the box wraps the whole globe; every column qualifies
        }
        long cellCount = (long) (lastRow - firstRow + 1) * columnSpan;
        if (cellCount > maxCells) {
            return null;
        }

        Set<String> cells = new LinkedHashSet<>();
        for (int row = firstRow; row <= lastRow; row++) {
            double latitude = -90d + (row + 0.5d) * cellHeight;
            for (long offset = 0; offset < columnSpan; offset++) {
                int column = (int) Math.floorMod(firstColumn + offset, (long) columns);
                double longitude = -180d + (column + 0.5d) * cellWidth;
                cells.add(Geohash.encode(latitude, longitude, precision));
            }
        }
        return cells;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
