package com.raahi.dispatch.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class GeoGridTest {

    private static final GeoPoint DUBAI_MARINA = GeoPoint.of(25.08, 55.14);
    private static final int PRECISION = 5;

    @Test
    @DisplayName("a 5 km search around Dubai Marina covers 9 geohash cells")
    void coversNineCellsForFiveKilometres() {
        Set<String> cells = GeoGrid.cellsCovering(DUBAI_MARINA, 5d, PRECISION, 64);

        assertThat(cells).isNotNull().hasSize(9);
        assertThat(cells).contains(Geohash.encode(25.08, 55.14, PRECISION));
        assertThat(cells).allMatch(cell -> cell.length() == PRECISION);
    }

    @Test
    @DisplayName("a 1 km search fits in a single cell")
    void singleCellForSmallRadius() {
        assertThat(GeoGrid.cellsCovering(DUBAI_MARINA, 1d, PRECISION, 64)).hasSize(1);
    }

    @Test
    @DisplayName("neighbouring cells are included, not just the centre cell")
    void includesNeighbouringCells() {
        Set<String> cells = GeoGrid.cellsCovering(DUBAI_MARINA, 5d, PRECISION, 64);
        String centre = Geohash.encode(25.08, 55.14, PRECISION);

        // A driver just north-east of the centre cell, still inside the radius,
        // must be discoverable — that is the boundary case that a centre-cell-only
        // query would miss.
        String northEast = Geohash.encode(25.11, 55.18, PRECISION);

        assertThat(cells).contains(centre, northEast);
        assertThat(cells).doesNotContain(Geohash.encode(25.30, 55.60, PRECISION));
    }

    @Test
    @DisplayName("a search that would exceed the cell budget is refused, not fanned out")
    void refusesToExceedCellBudget() {
        assertThat(GeoGrid.cellsCovering(DUBAI_MARINA, 5d, PRECISION, 4)).isNull();
    }

    @Test
    @DisplayName("a circle crossing the antimeridian covers cells on both sides")
    void handlesAntimeridian() {
        // 179.99 +/- 0.045 degrees crosses 180, so the search must wrap.
        GeoPoint justWestOfTheLine = GeoPoint.of(0d, 179.99);

        Set<String> cells = GeoGrid.cellsCovering(justWestOfTheLine, 5d, PRECISION, 64);

        assertThat(cells).isNotNull();
        assertThat(cells).contains(
                Geohash.encode(0d, 179.99, PRECISION),
                Geohash.encode(0d, -179.99, PRECISION));
    }

    @Test
    @DisplayName("cells are stable for the same inputs")
    void deterministic() {
        assertThat(GeoGrid.cellsCovering(DUBAI_MARINA, 5d, PRECISION, 64))
                .isEqualTo(GeoGrid.cellsCovering(DUBAI_MARINA, 5d, PRECISION, 64));
    }
}
