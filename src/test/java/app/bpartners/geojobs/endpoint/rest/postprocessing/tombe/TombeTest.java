package app.bpartners.geojobs.endpoint.rest.postprocessing.tombe;

import static app.bpartners.geojobs.model.geometry.GeometryFactory.geometryFactory;
import static app.bpartners.geojobs.postprocessing.BoundaryMerger.*;
import static java.util.stream.Collectors.toSet;
import static org.junit.jupiter.api.Assertions.assertEquals;

import app.bpartners.geojobs.model.geometry.PolygonProvider;
import app.bpartners.geojobs.model.geometry.route.UnifiedRoute;
import app.bpartners.geojobs.model.geometry.route.UnionConf;
import app.bpartners.geojobs.postprocessing.GeoJsonLoader;
import app.bpartners.geojobs.postprocessing.model.LatLonPolygon;
import app.bpartners.geojobs.postprocessing.model.MinimumBoundingRectangle;
import app.bpartners.geojobs.postprocessing.model.TiledPolygon;
import app.bpartners.geojobs.postprocessing.model.TilingConf;
import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.algorithm.MinimumDiameter;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.util.AffineTransformation;
import org.locationtech.jts.index.strtree.STRtree;

@Slf4j
public class TombeTest {
  PolygonProvider polygonProvider = new PolygonProvider("/geometry/vgg/dijon.json");
  GeoJsonLoader geoJsonLoader = new GeoJsonLoader();

  @Test
  void run() {
    var tiledPolygons = polygonProvider.getTiledPolygons(false);
    var minAreaAllowed = 2000;

    var actual =
        merge(tiledPolygons).stream()
            .filter(t -> t.polygon().getArea() > minAreaAllowed)
            .collect(toSet());

    var rectangles = rectanglefy(actual);

    // new Geojson(rectangles).saveAsFile("cimetiere_v2.geojson");
  }

  /** Same post-processing as run(), on the VGG given by TOMBE_INPUT, written to TOMBE_OUTPUT. */
  @Test
  void run_from_vgg() {
    var input = System.getenv("TOMBE_INPUT");
    var output = System.getenv("TOMBE_OUTPUT");
    org.junit.jupiter.api.Assumptions.assumeTrue(
        input != null && new File(input).isFile(), input + " not found");
    org.junit.jupiter.api.Assumptions.assumeTrue(output != null, "TOMBE_OUTPUT not set");

    var tiledPolygons = new PolygonProvider(input).getTiledPolygons(true);
    var minAreaAllowed = 2000;

    var merged = merge(tiledPolygons);
    var actual =
        merged.stream().filter(t -> t.polygon().getArea() > minAreaAllowed).collect(toSet());
    var rectangles = rectanglefy(actual);
    var result = realignIfEnabled(rectangles);

    System.out.println(
        "TombeTest.run_from_vgg: "
            + tiledPolygons.size()
            + " tiled polygons -> "
            + merged.size()
            + " merged -> "
            + actual.size()
            + " with area > "
            + minAreaAllowed
            + " -> "
            + rectangles.size()
            + " rectangles");
    new app.bpartners.geojobs.postprocessing.Geojson(result).saveAsFile(output);
  }

  /**
   * TombeTest post-processing (pair merge, area filter, rectanglefy), then BboxBoundaryMerger on
   * its rectangles, converted back to tile-local polygons, to merge what is still cut by a tile
   * edge. Input TOMBE_INPUT (VGG), output TOMBE_OUTPUT (GeoJSON).
   */
  @Test
  void run_from_vgg_then_bbox() {
    var input = System.getenv("TOMBE_INPUT");
    var output = System.getenv("TOMBE_OUTPUT");
    org.junit.jupiter.api.Assumptions.assumeTrue(
        input != null && new File(input).isFile(), input + " not found");
    org.junit.jupiter.api.Assumptions.assumeTrue(output != null, "TOMBE_OUTPUT not set");

    var tiledPolygons = new PolygonProvider(input).getTiledPolygons(true);
    var minAreaAllowed = 2000;
    var merged = merge(tiledPolygons);
    var actual =
        merged.stream().filter(t -> t.polygon().getArea() > minAreaAllowed).collect(toSet());
    var rectangles = rectanglefy(actual);

    var tilingConf = TilingConf.getDefaultInstance();
    var retiled = rectangles.stream().map(r -> r.tiledPolygon(tilingConf)).collect(toSet());
    var bboxMerged =
        app.bpartners.geojobs.postprocessing.BboxBoundaryMerger.getDefaultInstance().apply(retiled);
    var result =
        realignIfEnabled(bboxMerged.stream().map(TiledPolygon::latLonPolygon).collect(toSet()));

    System.out.println(
        "TombeTest.run_from_vgg_then_bbox: "
            + tiledPolygons.size()
            + " tiled polygons -> "
            + merged.size()
            + " merged -> "
            + actual.size()
            + " with area > "
            + minAreaAllowed
            + " -> "
            + rectangles.size()
            + " rectangles -> "
            + result.size()
            + " after bbox merge");
    new app.bpartners.geojobs.postprocessing.Geojson(result).saveAsFile(output);
  }

  // Grid realignment: a tomb box is turned to the dominant orientation (modulo 90 deg) of the boxes
  // around it. Some detectors (best-tombe-map94-v3) tilt about a quarter of the boxes by 10-20 deg.
  static final double GRID_RADIUS_M = 25;
  static final double GRID_ROTATION_THRESHOLD_DEG = 3;
  static final double GRID_INLIER_DEG = 10;
  static final int GRID_MIN_NEIGHBOURS = 3;

  /** Realigns on the grid unless TOMBE_REALIGN=false. */
  private static Set<LatLonPolygon> realignIfEnabled(Set<LatLonPolygon> polygons) {
    if ("false".equalsIgnoreCase(System.getenv("TOMBE_REALIGN"))) {
      return polygons;
    }
    return realignOnGrid(polygons, GRID_RADIUS_M, GRID_ROTATION_THRESHOLD_DEG);
  }

  /**
   * Turns each box to the local grid orientation. The grid is computed from the boxes themselves:
   * circular mean (on 4 * angle, so modulo 90 deg) of the long-axis angles of the other boxes whose
   * centroid is less than radiusM away along x and along y, then a second mean on those within
   * GRID_INLIER_DEG of the first one, so that the tilted boxes do not pull the grid. A box further
   * than thresholdDeg from it is rotated around its centroid, dimensions kept. A box with fewer
   * than GRID_MIN_NEIGHBOURS neighbours is kept as is. The applied rotation (deg, counterclockwise,
   * 0 if none) is put in rotation_deg.
   *
   * <p>LatLonPolygon coordinates are x = lat, y = lon: computations are done in local meters (east,
   * north), with an equirectangular approximation, which is enough at the scale of a cemetery.
   */
  @SuppressWarnings("unchecked")
  static Set<LatLonPolygon> realignOnGrid(
      Set<LatLonPolygon> polygons, double radiusM, double thresholdDeg) {
    var latLons = new ArrayList<>(polygons);
    if (latLons.isEmpty()) {
      return polygons;
    }
    var lat0 =
        latLons.stream()
            .flatMap(p -> java.util.Arrays.stream(p.polygon().getCoordinates()))
            .mapToDouble(c -> c.x)
            .average()
            .orElseThrow();
    var lon0 =
        latLons.stream()
            .flatMap(p -> java.util.Arrays.stream(p.polygon().getCoordinates()))
            .mapToDouble(c -> c.y)
            .average()
            .orElseThrow();
    var kx = 111320 * Math.cos(Math.toRadians(lat0));
    var ky = 110540.0;

    var metric = new ArrayList<Polygon>();
    var angles = new double[latLons.size()];
    var tree = new STRtree();
    for (int i = 0; i < latLons.size(); i++) {
      var coords = latLons.get(i).polygon().getExteriorRing().getCoordinates();
      var m = new Coordinate[coords.length];
      for (int j = 0; j < coords.length; j++) {
        m[j] = new Coordinate((coords[j].y - lon0) * kx, (coords[j].x - lat0) * ky);
      }
      var polygon = geometryFactory.createPolygon(m);
      metric.add(polygon);
      angles[i] = longAxisAngleMod90(polygon);
      var c = polygon.getCentroid().getCoordinate();
      tree.insert(new Envelope(c), i);
    }

    var result = new HashSet<LatLonPolygon>();
    var rotated = 0;
    var withoutGrid = 0;
    for (int i = 0; i < latLons.size(); i++) {
      var polygon = metric.get(i);
      var c = polygon.getCentroid().getCoordinate();
      var search = new Envelope(c);
      search.expandBy(radiusM);
      var neighbours = new ArrayList<Integer>();
      // Square window (side 2 * radiusM), not a disc: it takes more neighbours, which gave a
      // better grid on Yutz (> 20 deg off: 0.4 % of the boxes, 1.2 % with a 25 m disc).
      for (var o : tree.query(search)) {
        var j = (Integer) o;
        if (j != i) {
          neighbours.add(j);
        }
      }
      var original = latLons.get(i).polygon();
      var userData =
          original.getUserData() instanceof Map<?, ?> data
              ? new HashMap<>((Map<String, Object>) data)
              : new HashMap<String, Object>();
      if (neighbours.size() < GRID_MIN_NEIGHBOURS) {
        withoutGrid++;
        userData.put("rotation_deg", 0.0);
        var copy = (Polygon) original.copy();
        copy.setUserData(userData);
        result.add(new LatLonPolygon(copy));
        continue;
      }
      var first = circularMean90(neighbours.stream().mapToDouble(j -> angles[j]).toArray());
      var inliers =
          neighbours.stream()
              .mapToDouble(j -> angles[j])
              .filter(a -> Math.abs(signedDiff90(a, first)) <= GRID_INLIER_DEG)
              .toArray();
      var grid = inliers.length >= GRID_MIN_NEIGHBOURS ? circularMean90(inliers) : first;
      var diff = signedDiff90(angles[i], grid);
      if (Math.abs(diff) <= thresholdDeg) {
        userData.put("rotation_deg", 0.0);
        var copy = (Polygon) original.copy();
        copy.setUserData(userData);
        result.add(new LatLonPolygon(copy));
        continue;
      }
      var turned =
          (Polygon)
              AffineTransformation.rotationInstance(Math.toRadians(-diff), c.x, c.y)
                  .transform(polygon);
      var back = turned.getExteriorRing().getCoordinates();
      var latLon = new Coordinate[back.length];
      for (int j = 0; j < back.length; j++) {
        latLon[j] = new Coordinate(back[j].y / ky + lat0, back[j].x / kx + lon0);
      }
      var realigned = geometryFactory.createPolygon(latLon);
      userData.put("rotation_deg", Math.round(-diff * 100) / 100.0);
      realigned.setUserData(userData);
      result.add(new LatLonPolygon(realigned));
      rotated++;
    }
    log.info(
        "Grid realignment: {} boxes, {} rotated (> {} deg), {} without enough neighbours",
        latLons.size(),
        rotated,
        thresholdDeg,
        withoutGrid);
    System.out.println(
        "TombeTest.realignOnGrid: "
            + latLons.size()
            + " boxes, "
            + rotated
            + " rotated, "
            + withoutGrid
            + " without enough neighbours");
    return result;
  }

  /** Angle in [0, 90) of the long side of the minimum-area rectangle around the polygon. */
  private static double longAxisAngleMod90(Polygon polygon) {
    var hull = polygon.convexHull().getCoordinates();
    var bestArea = Double.MAX_VALUE;
    var bestAngle = 0.0;
    for (int i = 0; i < hull.length - 1; i++) {
      var dx = hull[i + 1].x - hull[i].x;
      var dy = hull[i + 1].y - hull[i].y;
      if (dx == 0 && dy == 0) continue;
      var angle = Math.atan2(dy, dx);
      var cos = Math.cos(angle);
      var sin = Math.sin(angle);
      double minU = Double.MAX_VALUE, maxU = -Double.MAX_VALUE;
      double minV = Double.MAX_VALUE, maxV = -Double.MAX_VALUE;
      for (var p : hull) {
        var u = p.x * cos + p.y * sin;
        var v = -p.x * sin + p.y * cos;
        minU = Math.min(minU, u);
        maxU = Math.max(maxU, u);
        minV = Math.min(minV, v);
        maxV = Math.max(maxV, v);
      }
      var area = (maxU - minU) * (maxV - minV);
      if (area < bestArea) {
        bestArea = area;
        // the edge direction is along u: the long axis is u or v
        bestAngle = (maxU - minU) >= (maxV - minV) ? angle : angle + Math.PI / 2;
      }
    }
    return ((Math.toDegrees(bestAngle) % 90) + 90) % 90;
  }

  private static double circularMean90(double[] anglesDeg) {
    double sin = 0, cos = 0;
    for (var a : anglesDeg) {
      sin += Math.sin(Math.toRadians(4 * a));
      cos += Math.cos(Math.toRadians(4 * a));
    }
    return ((Math.toDegrees(Math.atan2(sin, cos)) / 4) % 90 + 90) % 90;
  }

  /** a - b modulo 90, in (-45, 45]. */
  private static double signedDiff90(double a, double b) {
    var d = ((a - b) % 90 + 90) % 90;
    return d > 45 ? d - 90 : d;
  }

  @Test
  void tilted_box_is_realigned_on_the_grid_of_its_neighbours() {
    // A row of 2 x 1 m boxes at 30 deg, and one of them tilted to 48 deg
    var lat0 = 49.35;
    var kx = 111320 * Math.cos(Math.toRadians(lat0));
    var ky = 110540.0;
    var boxes = new HashSet<LatLonPolygon>();
    LatLonPolygon tilted = null;
    for (int i = 0; i < 6; i++) {
      var angle = i == 3 ? 48 : 30;
      var box = box(i * 1.5, 0, 2, 1, angle, lat0, kx, ky);
      boxes.add(box);
      if (i == 3) tilted = box;
    }

    var actual = realignOnGrid(boxes, GRID_RADIUS_M, GRID_ROTATION_THRESHOLD_DEG);

    assertEquals(6, actual.size());
    var tiltedCentroid = tilted.polygon().getCentroid().getCoordinate();
    for (var p : actual) {
      var data = (Map<String, Object>) p.polygon().getUserData();
      var centroid = p.polygon().getCentroid().getCoordinate();
      var metric = toMetric(p.polygon(), lat0, kx, ky);
      var angle = longAxisAngleMod90(metric);
      assertEquals(30, angle, 0.5);
      if (centroid.distance(tiltedCentroid) < 1e-9) {
        assertEquals(-18, (double) data.get("rotation_deg"), 0.5);
      } else {
        assertEquals(0.0, data.get("rotation_deg"));
      }
    }
  }

  private static LatLonPolygon box(
      double cx,
      double cy,
      double length,
      double width,
      double angleDeg,
      double lat0,
      double kx,
      double ky) {
    var rect =
        geometryFactory.toGeometry(
            new Envelope(cx - length / 2, cx + length / 2, cy - width / 2, cy + width / 2));
    var turned =
        AffineTransformation.rotationInstance(Math.toRadians(angleDeg), cx, cy).transform(rect);
    var coords = turned.getCoordinates();
    var latLon = new Coordinate[coords.length];
    for (int i = 0; i < coords.length; i++) {
      latLon[i] = new Coordinate(coords[i].y / ky + lat0, coords[i].x / kx + 6.2);
    }
    var polygon = geometryFactory.createPolygon(latLon);
    polygon.setUserData(new HashMap<>(Map.of("label", "tombe")));
    return new LatLonPolygon(polygon);
  }

  private static Polygon toMetric(Polygon latLon, double lat0, double kx, double ky) {
    var coords = latLon.getCoordinates();
    var m = new Coordinate[coords.length];
    for (int i = 0; i < coords.length; i++) {
      m[i] = new Coordinate((coords[i].y - 6.2) * kx, (coords[i].x - lat0) * ky);
    }
    return geometryFactory.createPolygon(m);
  }

  @Test
  void run_from_geojson() {
    var geojsonFile = new File(getClass().getResource("/ivandry/ivandry.geojson").getFile());
    var polygons = geoJsonLoader.apply(geojsonFile);
    var inverted = invert(polygons);
    var minAreaAllowed = 1E-10; // pixel

    var tiledPolygons =
        inverted.stream()
            .filter(ll -> !ll.polygon().isEmpty())
            .map(latLon -> latLon.tiledPolygon(TilingConf.getDefaultInstance()))
            .collect(toSet());

    var rectangles =
        rectanglefy(tiledPolygons).stream()
            .filter(t -> t.polygon().getArea() > minAreaAllowed)
            .collect(toSet());

    // new Geojson(rectangles).saveAsFile("claus_postprocessed.geojson");
  }

  private Set<TiledPolygon> merge(Set<TiledPolygon> polygons) {
    var result = new HashSet<TiledPolygon>();
    var toSkip = new HashSet<Polygon>();

    var progress = 0;
    var size = polygons.size();

    for (var p : polygons) {
      log.info("progression {}/{}", progress++, size);
      var polygon = p.polygon();

      if (toSkip.contains(polygon)) {
        continue;
      }

      var pair = findPair(p, polygons);

      if (pair.isEmpty()) {
        result.add(p);
        continue;
      }

      var toUnify = Set.of(pair.getFirst(), polygon);
      toSkip.addAll(toUnify);

      var unified = new UnifiedRoute(toUnify, UnionConf.getDefaultInstance()).unified();
      for (var u : unified) {
        var convexHull = u.convexHull();
        var md = new MinimumDiameter(convexHull);
        var minRect = (Polygon) md.getMinimumRectangle();
        minRect.setUserData(u.getUserData());
        result.add(new TiledPolygon(minRect, p.type(), p.originTile(), p.tilingConf()));
      }
    }
    return result;
  }

  private LinkedHashSet<Polygon> findPair(TiledPolygon p, Set<TiledPolygon> polygons) {
    return polygons.stream()
        .map(t -> withOffset(t, p.originTile(), TilingConf.getDefaultInstance()))
        .filter(t -> findBinome(p, t))
        .map(TiledPolygon::polygon)
        .sorted(Comparator.comparing(Polygon::getArea))
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  private boolean findBinome(TiledPolygon p, TiledPolygon t) {
    var pOrigin = p.originTile();
    var tOrigin = t.originTile();
    var pPolygon = p.polygon();
    var tPolygon = t.polygon();

    if (pOrigin.equals(tOrigin)) {
      return false;
    }

    if (tPolygon.getArea() > 3000 && pPolygon.getArea() > 3000) {
      return false;
    }

    var dx = Math.abs(pOrigin.x() - tOrigin.x());
    var dy = Math.abs(pOrigin.y() - tOrigin.y());

    var pRect = new MinimumBoundingRectangle(p);
    var tRect = new MinimumBoundingRectangle(t);

    var inter = pRect.intersection(tRect);

    return inter > 50 && dx <= 1 && dy <= 1 && Math.abs(pRect.getWidth() - tRect.getHeight()) < 10;
  }

  private Set<LatLonPolygon> rectanglefy(Set<TiledPolygon> polygons) {

    var rectangles =
        polygons.stream()
            .map(
                t -> {
                  var rect = new MinimumBoundingRectangle(t);
                  var width = (int) Math.floor(rect.getWidth() / 10.0) * 10;
                  var height = 90;
                  return rect.toEq().toMinimumBoundingRectangle(width, height).toTiledPolygon();
                })
            .collect(toSet());

    var tmp = rectangles.stream().map(TiledPolygon::latLonPolygon).collect(toSet());
    var iouAllowed = 0.3;

    return noSuperposition(tmp, iouAllowed);
  }
}
