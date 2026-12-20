package app.bpartners.geojobs.endpoint.rest.postprocessing;

import static app.bpartners.geojobs.model.geometry.GeometryFactory.geometryFactory;
import static app.bpartners.geojobs.model.geometry.route.ObjectType.passage_pieton;
import static app.bpartners.geojobs.model.geometry.route.ObjectType.piscine;
import static app.bpartners.geojobs.repository.model.detection.DetectableType.PASSAGE_PIETON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import app.bpartners.geojobs.model.geometry.IntXY;
import app.bpartners.geojobs.model.geometry.PolygonProvider;
import app.bpartners.geojobs.model.geometry.route.ObjectType;
import app.bpartners.geojobs.postprocessing.BboxBoundaryMerger;
import app.bpartners.geojobs.postprocessing.BoundaryMerger;
import app.bpartners.geojobs.postprocessing.Geojson;
import app.bpartners.geojobs.postprocessing.model.TiledPolygon;
import app.bpartners.geojobs.postprocessing.model.TilingConf;
import java.io.File;
import java.util.HashMap;
import java.util.Objects;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;

class BboxBoundaryMergerTest {
  private static final TilingConf TILING_CONF = new TilingConf(20, 1024);
  private final BboxBoundaryMerger subject = BboxBoundaryMerger.getDefaultInstance();

  private static TiledPolygon box(
      int tileX, int tileY, double minX, double minY, double maxX, double maxY, ObjectType type) {
    var polygon =
        geometryFactory.createPolygon(
            new Coordinate[] {
              new Coordinate(minX, minY),
              new Coordinate(maxX, minY),
              new Coordinate(maxX, maxY),
              new Coordinate(minX, maxY),
              new Coordinate(minX, minY)
            });
    var userData = new HashMap<String, Object>();
    userData.put("label", type.name());
    userData.put("filename", "20_" + tileX + "_" + tileY + ".jpg");
    polygon.setUserData(userData);
    return new TiledPolygon(polygon, type, new IntXY(tileX, tileY), TILING_CONF);
  }

  private static TiledPolygon polygon(int tileX, int tileY, Coordinate[] coordinates) {
    var polygon = geometryFactory.createPolygon(coordinates);
    polygon.setUserData(new HashMap<String, Object>(java.util.Map.of("label", "passage_pieton")));
    return new TiledPolygon(polygon, passage_pieton, new IntXY(tileX, tileY), TILING_CONF);
  }

  private static TiledPolygon box(
      int tileX, int tileY, double minX, double minY, double maxX, double maxY) {
    return box(tileX, tileY, minX, minY, maxX, maxY, passage_pieton);
  }

  @Test
  void box_cut_by_vertical_tile_edge_is_merged_into_one_envelope() {
    var left = box(10, 10, 900, 400, 1024, 460);
    var right = box(11, 10, 0, 405, 80, 465);

    var actual = subject.apply(Set.of(left, right));

    assertEquals(1, actual.size());
    var merged = actual.iterator().next();
    assertEquals(new IntXY(10, 10), merged.originTile());
    assertEquals(new Envelope(900, 1104, 400, 465), merged.polygon().getEnvelopeInternal());
    assertEquals(204 * 65, merged.polygon().getArea(), 1e-6);
    assertEquals(5, merged.polygon().getCoordinates().length);
  }

  @Test
  void rotated_box_cut_by_tile_edge_is_rebuilt_as_one_oriented_box() {
    // A 200 x 60 box rotated by 14 degrees, centred on the edge between tiles (10, 10) and (11, 10)
    var original =
        (org.locationtech.jts.geom.Polygon)
            org.locationtech.jts.geom.util.AffineTransformation.rotationInstance(
                    Math.toRadians(14), 1024, 450)
                .transform(geometryFactory.toGeometry(new Envelope(924, 1124, 420, 480)));
    var leftPart =
        original.intersection(geometryFactory.toGeometry(new Envelope(0, 1024, 0, 1024)));
    var rightPart =
        original
            .intersection(geometryFactory.toGeometry(new Envelope(1024, 2048, 0, 1024)))
            .copy(); // intersection may share coordinates with original: shift a copy
    rightPart.apply(
        org.locationtech.jts.geom.util.AffineTransformation.translationInstance(-1024, 0));
    var left = polygon(10, 10, leftPart.getCoordinates());
    var right = polygon(11, 10, rightPart.getCoordinates());

    var actual = subject.apply(Set.of(left, right));

    assertEquals(1, actual.size());
    var merged = actual.iterator().next().polygon();
    assertEquals(5, merged.getCoordinates().length);
    assertTrue(
        org.locationtech.jts.algorithm.distance.DiscreteHausdorffDistance.distance(merged, original)
            < 0.5);
  }

  @Test
  void two_objects_meeting_at_the_edge_as_an_l_are_not_merged() {
    // A horizontal crosswalk ending on the edge, a vertical one starting from it
    var horizontal = box(10, 10, 800, 400, 1024, 460);
    var vertical = box(11, 10, 0, 400, 60, 700);

    var actual = subject.apply(Set.of(horizontal, vertical));

    assertEquals(Set.of(horizontal, vertical), actual);
  }

  @Test
  void merged_box_keeps_the_best_confidence_and_its_parts() {
    var left = box(10, 10, 900, 400, 1024, 460);
    var right = box(11, 10, 0, 405, 80, 465);
    userData(left).put("confidence", 0.4);
    userData(right).put("confidence", 0.9);

    var merged = userData(subject.apply(Set.of(left, right)).iterator().next());

    assertEquals(0.9, merged.get("confidence"));
    assertEquals(0.4, merged.get("confidence_min"));
    assertEquals(2, merged.get("n_parts"));
    assertEquals("20_10_10.jpg,20_11_10.jpg", merged.get("filenames"));
  }

  @SuppressWarnings("unchecked")
  private static java.util.Map<String, Object> userData(TiledPolygon tp) {
    return (java.util.Map<String, Object>) tp.polygon().getUserData();
  }

  @Test
  void small_gap_at_the_tile_edge_is_closed() {
    var left = box(10, 10, 900, 400, 1021, 460);
    var right = box(11, 10, 2, 400, 80, 460);

    var actual = subject.apply(Set.of(left, right));

    assertEquals(1, actual.size());
    var merged = actual.iterator().next().polygon();
    assertEquals(new Envelope(900, 1104, 400, 460), merged.getEnvelopeInternal());
    assertEquals(204 * 60, merged.getArea(), 1e-6);
  }

  @Test
  void box_cut_by_horizontal_tile_edge_is_merged_into_one_envelope() {
    var top = box(10, 10, 300, 950, 360, 1024);
    var bottom = box(10, 11, 298, 0, 362, 70);

    var actual = subject.apply(Set.of(top, bottom));

    assertEquals(1, actual.size());
    var merged = actual.iterator().next();
    assertEquals(new IntXY(10, 10), merged.originTile());
    assertEquals(new Envelope(298, 362, 950, 1094), merged.polygon().getEnvelopeInternal());
  }

  @Test
  void close_boxes_not_touching_the_tile_edge_are_not_merged() {
    var left = box(10, 10, 900, 400, 1000, 460);
    var right = box(11, 10, 20, 400, 100, 460);

    var actual = subject.apply(Set.of(left, right));

    assertEquals(Set.of(left, right), actual);
  }

  @Test
  void boxes_touching_the_edge_without_overlap_along_it_are_not_merged() {
    var left = box(10, 10, 950, 100, 1024, 160);
    var right = box(11, 10, 0, 300, 70, 360);

    var actual = subject.apply(Set.of(left, right));

    assertEquals(Set.of(left, right), actual);
  }

  @Test
  void a_box_is_merged_with_its_best_match_only() {
    var left = box(10, 10, 950, 400, 1024, 500);
    var bestMatch = box(11, 10, 0, 410, 60, 500);
    var sideBySide = box(11, 10, 0, 440, 60, 540);

    var actual = subject.apply(Set.of(left, bestMatch, sideBySide));

    assertEquals(2, actual.size());
    assertEquals(
        Set.of(new Envelope(950, 1084, 400, 500), new Envelope(0, 60, 440, 540)),
        actual.stream()
            .map(tp -> tp.polygon().getEnvelopeInternal())
            .collect(java.util.stream.Collectors.toSet()));
  }

  @Test
  void boxes_of_different_types_are_not_merged() {
    var left = box(10, 10, 900, 400, 1024, 460, passage_pieton);
    var right = box(11, 10, 0, 400, 80, 460, piscine);

    var actual = subject.apply(Set.of(left, right));

    assertEquals(Set.of(left, right), actual);
  }

  @Test
  void boxes_in_the_same_tile_are_not_merged() {
    var a = box(10, 10, 950, 400, 1024, 460);
    var b = box(10, 10, 950, 455, 1024, 520);

    var actual = subject.apply(Set.of(a, b));

    assertEquals(Set.of(a, b), actual);
  }

  @Test
  void box_on_a_four_tiles_corner_is_merged_into_one_envelope() {
    var topLeft = box(10, 10, 980, 980, 1024, 1024);
    var topRight = box(11, 10, 0, 985, 40, 1024);
    var bottomLeft = box(10, 11, 978, 0, 1024, 30);
    var bottomRight = box(11, 11, 0, 0, 45, 35);

    var actual = subject.apply(Set.of(topLeft, topRight, bottomLeft, bottomRight));

    assertEquals(1, actual.size());
    var merged = actual.iterator().next();
    assertEquals(new IntXY(10, 10), merged.originTile());
    assertEquals(new Envelope(978, 1069, 980, 1059), merged.polygon().getEnvelopeInternal());
  }

  @Test
  void box_spanning_three_tiles_is_merged_into_one_envelope() {
    var left = box(10, 10, 1000, 500, 1024, 540);
    var middle = box(11, 10, 0, 498, 1024, 542);
    var right = box(12, 10, 0, 502, 30, 538);

    var actual = subject.apply(Set.of(left, middle, right));

    assertEquals(1, actual.size());
    assertEquals(
        new Envelope(1000, 2078, 498, 542),
        actual.iterator().next().polygon().getEnvelopeInternal());
  }

  @Test
  void boundary_merger_uses_bbox_merge_for_passage_pieton() {
    var boundaryMerger = new BoundaryMerger(4000, 41, true);
    var left = box(531537, 360720, 900, 400, 1024, 460);
    var right = box(531538, 360720, 0, 405, 80, 465);
    var isolated = box(531538, 360720, 500, 600, 560, 700);

    var actual = boundaryMerger.apply(Set.of(left, right, isolated), PASSAGE_PIETON);

    assertEquals(2, actual.size());
  }

  @Test
  void run_from_vgg() {
    var detectionsDir =
        "/home/smadani/birdia/Detections-BIRDIA/Pathway-93-detection/detection-results-concatenated/";
    var input =
        Objects.requireNonNullElse(
            System.getenv("BBOX_MERGE_INPUT"),
            detectionsDir + "passage_pietons-label-idf-all-annotations.json");
    var output =
        Objects.requireNonNullElse(
            System.getenv("BBOX_MERGE_OUTPUT"),
            detectionsDir + "passage_pietons-bbox-merged-idf.geojson");
    assumeTrue(new File(input).isFile(), input + " not found");
    var polygonProvider = new PolygonProvider(input);
    var tiledPolygons = polygonProvider.getTiledPolygons(true);

    var unified = new BoundaryMerger(4000, 41, true).apply(tiledPolygons, PASSAGE_PIETON);

    System.out.println(
        "run_from_vgg (bbox): "
            + tiledPolygons.size()
            + " tiled polygons -> "
            + unified.size()
            + " merged");
    assertTrue(!unified.isEmpty());
    new Geojson(unified).saveAsFile(output);
  }
}
