package com.raahi.dispatch.domain;

/**
 * Geohash encoding (base32, classic interleaved bit layout).
 *
 * <p>Chosen over an ad-hoc lat/lon grid because the cell size is a documented
 * function of the precision and the encoding is standard, so the cells can be
 * inspected with any geohash tool.</p>
 *
 * <p>Bit layout for precision {@code p}: {@code 5p} bits total, of which
 * {@code ceil(5p/2)} encode longitude and {@code floor(5p/2)} latitude, so a
 * cell is slightly wider than tall.</p>
 *
 * <p>This class only encodes. {@link GeoGrid} does not decode a hash to find
 * neighbouring cells; it enumerates the search bounding box on an integer
 * row/column grid using the bit counts above and encodes each cell centre. That
 * keeps cell selection independent of any particular string.</p>
 */
public final class Geohash {

    private static final char[] BASE32 = "0123456789bcdefghjkmnpqrstuvwxyz".toCharArray();

    private Geohash() {
    }

    public static String encode(double latitude, double longitude, int precision) {
        if (precision < 1 || precision > 12) {
            throw new IllegalArgumentException("precision must be between 1 and 12");
        }
        double latMin = -90d;
        double latMax = 90d;
        double lonMin = -180d;
        double lonMax = 180d;

        StringBuilder hash = new StringBuilder(precision);
        boolean longitudeBit = true;
        int bits = 0;
        int current = 0;

        while (hash.length() < precision) {
            if (longitudeBit) {
                double mid = (lonMin + lonMax) / 2d;
                if (longitude >= mid) {
                    current = (current << 1) | 1;
                    lonMin = mid;
                } else {
                    current = current << 1;
                    lonMax = mid;
                }
            } else {
                double mid = (latMin + latMax) / 2d;
                if (latitude >= mid) {
                    current = (current << 1) | 1;
                    latMin = mid;
                } else {
                    current = current << 1;
                    latMax = mid;
                }
            }
            longitudeBit = !longitudeBit;
            if (++bits == 5) {
                hash.append(BASE32[current]);
                bits = 0;
                current = 0;
            }
        }
        return hash.toString();
    }

    /** Bits allocated to longitude for a given precision. */
    public static int longitudeBits(int precision) {
        return (5 * precision + 1) / 2;
    }

    /** Bits allocated to latitude for a given precision. */
    public static int latitudeBits(int precision) {
        return (5 * precision) / 2;
    }

    public static double cellWidthDegrees(int precision) {
        return 360d / Math.pow(2, longitudeBits(precision));
    }

    public static double cellHeightDegrees(int precision) {
        return 180d / Math.pow(2, latitudeBits(precision));
    }

    /** Number of cell columns around the globe at this precision. */
    public static int columnCount(int precision) {
        return (int) Math.pow(2, longitudeBits(precision));
    }

    public static int rowCount(int precision) {
        return (int) Math.pow(2, latitudeBits(precision));
    }
}
