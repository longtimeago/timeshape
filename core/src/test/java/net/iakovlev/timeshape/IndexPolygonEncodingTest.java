package net.iakovlev.timeshape;

import com.esri.core.geometry.Envelope;
import com.esri.core.geometry.GeometryEngine;
import com.esri.core.geometry.OperatorIntersects;
import com.esri.core.geometry.Point;
import com.esri.core.geometry.Polygon;
import com.esri.core.geometry.SpatialReference;
import net.iakovlev.timeshape.proto.Geojson;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Regression test for {@code Index.buildPoly}, which encodes polygons as ESRI shape records.
 * Uses synthetic multi-ring polygons with holes, explicitly closed and open rings, and compares
 * the index against polygons built the previous way (startPath/lineTo).
 */
@RunWith(Parameterized.class)
public class IndexPolygonEncodingTest {
    private static final SpatialReference WGS84 = SpatialReference.create(4326);
    private static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");
    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");
    private static final ZoneId MADRID = ZoneId.of("Europe/Madrid");

    // Berlin: square [0,10] (counter-clockwise, explicitly closed) with hole [4,6] (clockwise, closed).
    private static final Geojson.Polygon BERLIN_POLY = polygon(
            ring(true, 0, 0, 10, 0, 10, 10, 0, 10),
            ring(true, 4, 4, 4, 6, 6, 6, 6, 4));
    // Paris part 1: island [4.5,5.5] inside Berlin's hole, explicitly closed.
    private static final Geojson.Polygon PARIS_ISLAND = polygon(
            ring(true, 4.5, 4.5, 5.5, 4.5, 5.5, 5.5, 4.5, 5.5));
    // Paris part 2: square [20,30] with a hole [24,26]; outer ring left open, hole closed.
    private static final Geojson.Polygon PARIS_HOLED = polygon(
            ring(false, 20, 20, 30, 20, 30, 30, 20, 30),
            ring(true, 24, 24, 24, 26, 26, 26, 26, 24));
    // Madrid: far away, outside the bounded-initialization envelope; triangle with two holes.
    private static final Geojson.Polygon MADRID_POLY = polygon(
            ring(true, 100, 0, 120, 0, 110, 20),
            ring(true, 105, 2, 107, 2, 106, 4),
            ring(true, 113, 2, 115, 2, 114, 4));

    private static final List<Geojson.Feature> FEATURES = Arrays.asList(
            feature(BERLIN, Geojson.Geometry.newBuilder().setPolygon(BERLIN_POLY).build()),
            feature(PARIS, Geojson.Geometry.newBuilder().setMultiPolygon(
                    Geojson.MultiPolygon.newBuilder().addCoordinates(PARIS_ISLAND).addCoordinates(PARIS_HOLED)).build()),
            feature(MADRID, Geojson.Geometry.newBuilder().setPolygon(MADRID_POLY).build()));

    @Parameterized.Parameters(name = "accelerate={0}")
    public static Collection<Object[]> data() {
        return Arrays.asList(new Object[][]{{false}, {true}});
    }

    private final boolean accelerate;

    public IndexPolygonEncodingTest(boolean accelerate) {
        this.accelerate = accelerate;
    }

    @Test
    public void interiorHoleAndBoundaryPoints() {
        Index index = Index.build(FEATURES.stream(), FEATURES.size(), new Envelope(-180, -90, 180, 90), accelerate);
        // interior
        assertEquals(Collections.singletonList(BERLIN), index.query(2, 2));
        assertEquals(Collections.singletonList(PARIS), index.query(22, 22));
        assertEquals(Collections.singletonList(MADRID), index.query(10, 110));
        // holes
        assertEquals(Collections.emptyList(), index.query(4.2, 4.2));
        assertEquals(Collections.emptyList(), index.query(25, 25));
        assertEquals(Collections.emptyList(), index.query(3, 106));
        assertEquals(Collections.emptyList(), index.query(3, 114));
        // island inside a hole
        assertEquals(Collections.singletonList(PARIS), index.query(5, 5));
        // boundaries: outer edge, outer vertex, hole edge, closing edge of an open ring
        assertEquals(Collections.singletonList(BERLIN), index.query(5, 0));
        assertEquals(Collections.singletonList(BERLIN), index.query(10, 10));
        assertEquals(Collections.singletonList(BERLIN), index.query(5, 4));
        assertEquals(Collections.singletonList(PARIS), index.query(25, 20));
        assertEquals(Collections.singletonList(PARIS), index.query(25, 24));
        // outside
        assertEquals(Collections.emptyList(), index.query(15, 15));
    }

    @Test
    public void matchesLegacyConstructionOnGrid() {
        Index index = Index.build(FEATURES.stream(), FEATURES.size(), new Envelope(-180, -90, 180, 90), accelerate);
        assertMatchesLegacy(index, FEATURES, -2, 32, -2, 32);
        assertMatchesLegacy(index, FEATURES, 98, 122, -2, 22);
    }

    @Test
    public void boundedByEnvelopeMatchesLegacyConstruction() {
        Envelope bounds = new Envelope(-1, -1, 35, 35);
        Index index = Index.build(FEATURES.stream(), FEATURES.size(), bounds, accelerate);
        List<Geojson.Feature> expectedFeatures = FEATURES.stream()
                .filter(f -> legacyPolygons(f).allMatch(p -> GeometryEngine.contains(bounds, p, WGS84)))
                .collect(Collectors.toList());
        assertEquals(2, expectedFeatures.size());
        assertEquals(Arrays.asList(BERLIN, PARIS, PARIS), index.getKnownZoneIds());
        assertMatchesLegacy(index, expectedFeatures, -2, 32, -2, 32);
        assertEquals(Collections.emptyList(), index.query(10, 110));
    }

    @Test
    public void boundedByZonesMatchesLegacyConstruction() {
        Index index = Index.build(FEATURES.stream(), FEATURES.size(),
                new HashSet<>(Arrays.asList(PARIS, MADRID)), accelerate);
        List<Geojson.Feature> expectedFeatures = Arrays.asList(FEATURES.get(1), FEATURES.get(2));
        assertEquals(Arrays.asList(PARIS, PARIS, MADRID), index.getKnownZoneIds());
        assertMatchesLegacy(index, expectedFeatures, -2, 32, -2, 32);
        assertMatchesLegacy(index, expectedFeatures, 98, 122, -2, 22);
    }

    @Test
    public void geometryEqualsLegacyConstruction() {
        Index index = Index.build(FEATURES.stream(), FEATURES.size(), new Envelope(-180, -90, 180, 90), accelerate);
        List<Polygon> expected = FEATURES.stream().flatMap(IndexPolygonEncodingTest::legacyPolygons)
                .collect(Collectors.toList());
        List<Index.Entry> entries = entries(index);
        assertEquals(expected.size(), entries.size());
        for (int i = 0; i < expected.size(); i++) {
            Polygon actual = (Polygon) entries.get(i).geometry;
            assertEquals(expected.get(i).getPathCount(), actual.getPathCount());
            assertTrue("polygon " + i + " differs from legacy construction",
                    GeometryEngine.equals(expected.get(i), actual, WGS84));
        }
    }

    /** Every 0.25 degree point in the box, which hits all edges and vertices of the synthetic polygons. */
    private static void assertMatchesLegacy(Index index, List<Geojson.Feature> features,
                                            double minLon, double maxLon, double minLat, double maxLat) {
        OperatorIntersects intersects = OperatorIntersects.local();
        for (double lon = minLon; lon <= maxLon; lon += 0.25) {
            for (double lat = minLat; lat <= maxLat; lat += 0.25) {
                Point point = new Point(lon, lat);
                List<String> expected = new ArrayList<>();
                for (Geojson.Feature f : features) {
                    legacyPolygons(f).filter(p -> intersects.execute(p, point, WGS84, null))
                            .forEach(p -> expected.add(f.getProperties(0).getValueString()));
                }
                List<String> actual = index.query(lat, lon).stream().map(ZoneId::getId).collect(Collectors.toList());
                Collections.sort(expected);
                Collections.sort(actual);
                assertEquals("lat=" + lat + ", lon=" + lon, expected, actual);
            }
        }
    }

    /** The construction {@code Index.buildPoly} used before switching to the ESRI shape importer. */
    private static Polygon legacyPoly(Geojson.Polygon from) {
        Polygon poly = new Polygon();
        from.getCoordinatesList().stream()
                .map(Geojson.LineString::getCoordinatesList)
                .forEachOrdered(lp -> {
                    poly.startPath(lp.get(0).getLon(), lp.get(0).getLat());
                    lp.subList(1, lp.size()).forEach(p -> poly.lineTo(p.getLon(), p.getLat()));
                });
        return poly;
    }

    private static Stream<Polygon> legacyPolygons(Geojson.Feature f) {
        Geojson.Geometry g = f.getGeometry();
        return g.hasPolygon()
                ? Stream.of(legacyPoly(g.getPolygon()))
                : g.getMultiPolygon().getCoordinatesList().stream().map(IndexPolygonEncodingTest::legacyPoly);
    }

    @SuppressWarnings("unchecked")
    private static List<Index.Entry> entries(Index index) {
        try {
            java.lang.reflect.Field field = Index.class.getDeclaredField("zoneIds");
            field.setAccessible(true);
            return (List<Index.Entry>) field.get(index);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static Geojson.Feature feature(ZoneId zone, Geojson.Geometry geometry) {
        return Geojson.Feature.newBuilder()
                .setGeometry(geometry)
                .addProperties(Geojson.Property.newBuilder().setKey("tzid").setValueString(zone.getId()))
                .build();
    }

    private static Geojson.Polygon polygon(Geojson.LineString... rings) {
        return Geojson.Polygon.newBuilder().addAllCoordinates(Arrays.asList(rings)).build();
    }

    /** Ring from lon/lat pairs; {@code closed} repeats the first vertex at the end, as GeoJSON does. */
    private static Geojson.LineString ring(boolean closed, double... lonLat) {
        Geojson.LineString.Builder b = Geojson.LineString.newBuilder();
        for (int i = 0; i < lonLat.length; i += 2) {
            b.addCoordinates(position(lonLat[i], lonLat[i + 1]));
        }
        if (closed) {
            b.addCoordinates(position(lonLat[0], lonLat[1]));
        }
        return b.build();
    }

    private static Geojson.Position position(double lon, double lat) {
        return Geojson.Position.newBuilder().setLon((float) lon).setLat((float) lat).build();
    }
}
