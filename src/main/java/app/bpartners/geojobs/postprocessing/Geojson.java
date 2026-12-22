package app.bpartners.geojobs.postprocessing;

import static java.util.stream.Collectors.toSet;

import app.bpartners.geojobs.postprocessing.model.LatLonPolygon;
import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.geotools.api.feature.simple.SimpleFeature;
import org.geotools.geojson.feature.FeatureJSON;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.MultiPolygon;
import org.locationtech.jts.geom.Polygon;

@Accessors(fluent = true)
@Getter
public class Geojson {

  // The pretty printer is set once on the generator (see generator()): ObjectMapper.writeValue on a
  // generator keeps it, so nested features are indented as in a single writeValueAsString.
  private static final ObjectMapper MAPPER =
      new ObjectMapper().disable(SerializationFeature.FLUSH_AFTER_WRITE_VALUE);

  private final Set<LatLonPolygon> polygons;

  public Geojson(Set<LatLonPolygon> polygons) {
    this.polygons = polygons;
  }

  public Geojson(File geojsonPath) {
    this(latLonPolygon(geojsonPath));
  }

  private static Set<LatLonPolygon> latLonPolygon(File geojsonPath) {
    Set<LatLonPolygon> latLonPolygons = new HashSet<>();

    var featureJson = new FeatureJSON();
    try (FileReader reader = new FileReader(geojsonPath)) {
      var featureCollection = featureJson.readFeatureCollection(reader);
      try (var featuresIterator = featureCollection.features()) {
        while (featuresIterator.hasNext()) {
          SimpleFeature feature = (SimpleFeature) featuresIterator.next();
          Polygon polygon = getPolygon(feature);
          latLonPolygons.add(new LatLonPolygon(polygon));
        }
      }
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
    return latLonPolygons;
  }

  private static Polygon getPolygon(SimpleFeature feature) {
    var userData = new HashMap<String, Object>();
    var confidence =
        feature.getProperty("confidence") == null
            ? null
            : feature.getProperty("confidence").getValue();
    userData.put("label", feature.getProperty("label").getValue());
    userData.put("confidence", confidence);
    Polygon polygon;
    try {
      polygon = (Polygon) feature.getDefaultGeometry();
    } catch (ClassCastException e) {
      var multiPolygon = (MultiPolygon) feature.getDefaultGeometry();
      if (multiPolygon.getNumGeometries() != 1) {
        throw new RuntimeException(
            "Only mulitpolygons with single polygon supported but got: " + multiPolygon);
      }
      polygon = (Polygon) multiPolygon.getGeometryN(0);
    }
    polygon.setUserData(userData);
    return polygon;
  }

  /** The GeoJSON as a String. Limited to ~2 GB by Java: use saveAsFile for large outputs. */
  public String stringValue() {
    var writer = new StringWriter();
    try (var generator = generator(MAPPER.getFactory().createGenerator(writer))) {
      writeGeojson(generator);
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
    return writer.toString();
  }

  /**
   * Writes the GeoJSON to the file feature by feature, without building it in memory first: the
   * whole String can exceed the Java String limit (~2 GB), and its intermediate lists the heap. The
   * file content is the same as stringValue().
   */
  public void saveAsFile(String outputFile) {
    try (var out = new BufferedOutputStream(new FileOutputStream(outputFile), 1 << 20);
        var generator = generator(MAPPER.getFactory().createGenerator(out, JsonEncoding.UTF8))) {
      writeGeojson(generator);
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
  }

  private static JsonGenerator generator(JsonGenerator generator) {
    generator.setPrettyPrinter(new DefaultPrettyPrinter());
    return generator;
  }

  // Same structure and key order as the former all-in-memory version (HashMaps serialized by
  // Jackson with the default pretty printer), but features are converted and written one by one.
  private void writeGeojson(JsonGenerator generator) throws IOException {
    var wktPolygons = polygons.stream().map(LatLonPolygon::polygon).collect(toSet());
    Map<String, Object> geoJson = new HashMap<>();
    geoJson.put("type", "FeatureCollection");
    geoJson.put("features", null);

    generator.writeStartObject();
    for (var key : geoJson.keySet()) {
      generator.writeFieldName(key);
      if (!"features".equals(key)) {
        MAPPER.writeValue(generator, geoJson.get(key));
        continue;
      }
      generator.writeStartArray();
      for (Polygon polygon : wktPolygons) {
        MAPPER.writeValue(generator, feature(polygon));
      }
      generator.writeEndArray();
    }
    generator.writeEndObject();
  }

  // Mostly ChatGPT-generated
  private static Map<String, Object> feature(Polygon polygon) {
    var userData = (Map<String, String>) polygon.getUserData();
    // Convert JTS Polygon to GeoJSON format
    List<List<List<Double>>> coordinates = new ArrayList<>();
    List<List<Double>> outerRing = new ArrayList<>();

    for (Coordinate coord : polygon.getExteriorRing().getCoordinates()) {
      outerRing.add(Arrays.asList(coord.y, coord.x));
    }
    coordinates.add(outerRing);

    // Handle holes (interior rings)
    for (int i = 0; i < polygon.getNumInteriorRing(); i++) {
      List<List<Double>> hole = new ArrayList<>();
      for (Coordinate coord : polygon.getInteriorRingN(i).getCoordinates()) {
        hole.add(Arrays.asList(coord.y, coord.x));
      }
      coordinates.add(hole);
    }

    Map<String, Object> feature = new HashMap<>();
    feature.put("type", "Feature");

    Map<String, Object> geometry = new HashMap<>();
    geometry.put("type", "Polygon");
    geometry.put("coordinates", coordinates);

    feature.put("geometry", geometry);
    feature.put("properties", userData); // Empty userData

    return feature;
  }
}
