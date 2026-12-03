package app.bpartners.geojobs.service.google.geocoding;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;

import app.bpartners.geojobs.service.PolygonInsideCircleDistanceComputer;
import app.bpartners.geojobs.service.geojson.GeometryConverter;
import app.bpartners.geojobs.service.google.geocoding.api.GoogleGeocodingClientApi;
import app.bpartners.geojobs.service.google.maps.AddressValidator;
import app.bpartners.geojobs.service.google.maps.GeoCodeApi;
import app.bpartners.geojobs.service.gouv.fr.rnb.RnbBuildingFinder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.n52.jackson.datatype.jts.JtsModule;
import org.springframework.web.client.RestTemplate;

@Slf4j
@Disabled("Local use only: calls the paid Google Geocoding API")
class AddressGeocodingIT {
  private static final String ID_HEADER = "ID";
  private static final String NAME_HEADER = "Nom";
  private static final String ADDRESS_HEADER = "Adresse";

  private final String googleApiKey = System.getenv("GOOGLE_API_KEY");
  private final ObjectMapper om = new ObjectMapper().registerModule(new JtsModule());
  private final GeometryConverter geometryConverter = new GeometryConverter();
  private final GoogleBuildingFinder googleBuildingFinder =
      new GoogleBuildingFinder(
          new GoogleGeocodingClientApi(new RestTemplate(), googleApiKey),
          new RnbBuildingFinder(
              geometryConverter,
              new PolygonInsideCircleDistanceComputer(),
              new GeoCodeApi(googleApiKey, new AddressValidator())),
          om);

  @SneakyThrows
  @Test
  void geocode_csv_addresses_to_geojson() {
    var inputPath = Path.of(requiredEnv("ADDRESSES_CSV"));
    var outputPath =
        Path.of(
            Optional.ofNullable(System.getenv("OUTPUT_GEOJSON"))
                .filter(value -> !value.isBlank())
                .orElse("build/address_footprints_" + System.currentTimeMillis() + ".geojson"));

    var rows = readRows(inputPath);
    ArrayNode features = om.createArrayNode();
    rows.forEach(row -> features.add(toFeature(row)));

    if (outputPath.getParent() != null) {
      Files.createDirectories(outputPath.getParent());
    }
    om.writerWithDefaultPrettyPrinter().writeValue(outputPath.toFile(), features);
    log.info("GeoJSON written to {}", outputPath.toAbsolutePath());
    assertEquals(rows.size(), features.size());
  }

  private ObjectNode toFeature(AddressRow row) {
    ObjectNode feature = om.createObjectNode();
    feature.put("type", "Feature");
    ObjectNode properties = feature.putObject("properties");
    properties.put(ID_HEADER, row.id());
    properties.put(NAME_HEADER, row.name());
    properties.put(ADDRESS_HEADER, row.address());
    feature.set("geometry", om.valueToTree(findFootprint(row)));
    return feature;
  }

  private Object findFootprint(AddressRow row) {
    try {
      return googleBuildingFinder.getBuildingMultiPolygon(row.address());
    } catch (Exception e) {
      log.error("Footprint not found for {} ({})", row.id(), row.address(), e);
      return null;
    }
  }

  private static List<AddressRow> readRows(Path csvPath) throws IOException {
    var lines = Files.readAllLines(csvPath, UTF_8).stream().filter(l -> !l.isBlank()).toList();
    if (lines.isEmpty()) {
      return List.of();
    }
    var header = stripBom(lines.get(0));
    var delimiter = header.contains(";") && !header.contains(",") ? ';' : ',';
    var headers = parseLine(header, delimiter);
    var idIndex = indexOf(headers, ID_HEADER);
    var nameIndex = indexOf(headers, NAME_HEADER);
    var addressIndex = indexOf(headers, ADDRESS_HEADER);

    var rows = new ArrayList<AddressRow>();
    for (int i = 1; i < lines.size(); i++) {
      var values = parseLine(lines.get(i), delimiter);
      rows.add(
          new AddressRow(
              valueAt(values, idIndex), valueAt(values, nameIndex), valueAt(values, addressIndex)));
    }
    return rows;
  }

  private static String stripBom(String line) {
    return line.startsWith("﻿") ? line.substring(1) : line;
  }

  private static int indexOf(List<String> headers, String name) throws IOException {
    for (int i = 0; i < headers.size(); i++) {
      if (headers.get(i).trim().equalsIgnoreCase(name)) {
        return i;
      }
    }
    throw new IOException("Missing CSV column " + name + " in " + headers);
  }

  private static String valueAt(List<String> values, int index) {
    return index < values.size() ? values.get(index).trim() : "";
  }

  private static List<String> parseLine(String line, char delimiter) {
    var values = new ArrayList<String>();
    var current = new StringBuilder();
    var inQuotes = false;
    for (int i = 0; i < line.length(); i++) {
      var c = line.charAt(i);
      if (inQuotes) {
        if (c == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') {
          current.append('"');
          i++;
        } else if (c == '"') {
          inQuotes = false;
        } else {
          current.append(c);
        }
      } else if (c == '"') {
        inQuotes = true;
      } else if (c == delimiter) {
        values.add(current.toString());
        current.setLength(0);
      } else {
        current.append(c);
      }
    }
    values.add(current.toString());
    return values;
  }

  private static String requiredEnv(String name) {
    return Optional.ofNullable(System.getenv(name))
        .filter(value -> !value.isBlank())
        .orElseThrow(() -> new IllegalStateException("Missing env var " + name));
  }

  private record AddressRow(String id, String name, String address) {}
}
