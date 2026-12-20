package app.bpartners.geojobs.endpoint.rest.postprocessing;

import static app.bpartners.geojobs.service.event.GeoJsonConversionTaskConsumer.NEIGHBOUR_SIZE;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import app.bpartners.geojobs.model.geometry.PolygonProvider;
import app.bpartners.geojobs.postprocessing.BoundaryMerger;
import app.bpartners.geojobs.postprocessing.Geojson;
import app.bpartners.geojobs.repository.model.detection.DetectableType;
import java.io.File;
import org.junit.jupiter.api.Test;

/**
 * Runs BoundaryMerger on a VGG file, with the production settings of DetectionBoundaryMerger: new
 * BoundaryMerger(type.getMinAreaThreshold(), NEIGHBOUR_SIZE, true).
 *
 * <p>BOUNDARY_MERGE_INPUT: VGG JSON, images named z_x_y.jpg, coordinates in 1024 px tiles (zoom
 * 20). BOUNDARY_MERGE_OUTPUT: GeoJSON written. BOUNDARY_MERGE_TYPE: DetectableType (e.g.
 * ESPACE_VERT). Skipped when BOUNDARY_MERGE_INPUT is not set or not found.
 */
class VggBoundaryMergerRunTest {

  @Test
  void run_from_vgg() {
    var input = System.getenv("BOUNDARY_MERGE_INPUT");
    var output = System.getenv("BOUNDARY_MERGE_OUTPUT");
    var type =
        DetectableType.valueOf(System.getenv().getOrDefault("BOUNDARY_MERGE_TYPE", "ESPACE_VERT"));
    assumeTrue(input != null && new File(input).isFile(), input + " not found");

    var t0 = System.currentTimeMillis();
    var tiledPolygons = new PolygonProvider(input).getTiledPolygons(true);
    System.out.println(
        "run_from_vgg ("
            + type
            + "): "
            + tiledPolygons.size()
            + " tiled polygons read in "
            + (System.currentTimeMillis() - t0) / 1000
            + " s");

    var merger = new BoundaryMerger(type.getMinAreaThreshold(), NEIGHBOUR_SIZE, true);
    var unified = merger.apply(tiledPolygons, type);
    System.out.println(
        "run_from_vgg ("
            + type
            + "): "
            + tiledPolygons.size()
            + " tiled polygons -> "
            + unified.size()
            + " merged in "
            + (System.currentTimeMillis() - t0) / 1000
            + " s");

    assertTrue(!unified.isEmpty());
    new Geojson(unified).saveAsFile(output);
    System.out.println("run_from_vgg: written " + output);
  }
}
