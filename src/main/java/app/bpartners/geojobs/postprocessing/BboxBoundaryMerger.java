package app.bpartners.geojobs.postprocessing;

import static app.bpartners.geojobs.model.geometry.GeometryFactory.geometryFactory;

import app.bpartners.geojobs.model.geometry.IntXY;
import app.bpartners.geojobs.postprocessing.model.TiledPolygon;
import java.util.*;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.util.AffineTransformation;
import org.locationtech.jts.operation.buffer.BufferOp;
import org.locationtech.jts.operation.buffer.BufferParameters;
import org.locationtech.jts.operation.union.UnaryUnionOp;
import org.locationtech.jts.simplify.TopologyPreservingSimplifier;

/**
 * Merges bounding boxes cut by tile boundaries.
 *
 * <p>Input polygons are in tile-local pixel coordinates. Two boxes from adjacent tiles are merged
 * only if both touch their shared tile edge, overlap enough along that edge (measured on the part
 * of each box lying against the edge, not on its whole envelope, which a rotated box inflates), and
 * together still look like one box: their union must fill at least minFillRatio of its minimum
 * rotated rectangle, so that two different objects meeting at the edge (an L, a staircase) are not
 * merged. Each box is matched with at most one box per direction, so side-by-side objects are not
 * chained into one block.
 *
 * <p>The merged result is the minimum rotated rectangle of its parts (an oriented bbox, like any
 * other detection) when they fill at least minFillRatio of it, and the union of the parts
 * otherwise. It is expressed relative to its top-left tile (which becomes the originTile of the
 * returned TiledPolygon), and carries the max confidence of its parts, plus n_parts, filenames and
 * confidence_min.
 */
@Slf4j
public class BboxBoundaryMerger implements Function<Set<TiledPolygon>, Set<TiledPolygon>> {
  private final double edgeTolerancePx;
  private final double minOverlapRatio;
  private final double minFillRatio;

  public BboxBoundaryMerger(double edgeTolerancePx, double minOverlapRatio, double minFillRatio) {
    this.edgeTolerancePx = edgeTolerancePx;
    this.minOverlapRatio = minOverlapRatio;
    this.minFillRatio = minFillRatio;
  }

  public static BboxBoundaryMerger getDefaultInstance() {
    return new BboxBoundaryMerger(5, 0.5, 0.7);
  }

  private record Box(int index, TiledPolygon tiledPolygon, Envelope envelope, int imgSize) {
    IntXY tile() {
      return tiledPolygon.originTile();
    }

    boolean touchesLeft(double tol) {
      return envelope.getMinX() <= tol;
    }

    boolean touchesRight(double tol) {
      return envelope.getMaxX() >= imgSize - tol;
    }

    boolean touchesTop(double tol) {
      return envelope.getMinY() <= tol;
    }

    boolean touchesBottom(double tol) {
      return envelope.getMaxY() >= imgSize - tol;
    }

    /** Envelope of the part of the box lying in the given strip, null if none. */
    Envelope partIn(Envelope strip) {
      try {
        var part = tiledPolygon.polygon().intersection(geometryFactory.toGeometry(strip));
        return part.isEmpty() ? null : part.getEnvelopeInternal();
      } catch (Exception e) {
        return envelope.intersection(strip);
      }
    }
  }

  private enum Direction {
    RIGHT,
    DOWN,
    DOWN_RIGHT,
    UP_RIGHT
  }

  private record Link(Direction direction, Box from, Box to, double score) {}

  @Override
  public Set<TiledPolygon> apply(Set<TiledPolygon> tiledPolygons) {
    var boxes = new ArrayList<Box>();
    var boxesByTile = new HashMap<IntXY, List<Box>>();
    for (var tp : tiledPolygons) {
      var box =
          new Box(boxes.size(), tp, tp.polygon().getEnvelopeInternal(), tp.tilingConf().imgSize());
      boxes.add(box);
      boxesByTile.computeIfAbsent(tp.originTile(), t -> new ArrayList<>()).add(box);
    }

    var links = candidateLinks(boxes, boxesByTile);
    links.sort(Comparator.comparingDouble(Link::score).reversed());

    var parent = new int[boxes.size()];
    for (int i = 0; i < parent.length; i++) parent[i] = i;
    var usedAsFrom = new HashSet<String>();
    var usedAsTo = new HashSet<String>();
    var accepted = 0;
    for (var link : links) {
      var fromKey = link.direction() + ":" + link.from().index();
      var toKey = link.direction() + ":" + link.to().index();
      if (usedAsFrom.contains(fromKey) || usedAsTo.contains(toKey)) continue;
      usedAsFrom.add(fromKey);
      usedAsTo.add(toKey);
      union(parent, link.from().index(), link.to().index());
      accepted++;
    }

    var components = new HashMap<Integer, List<Box>>();
    for (var box : boxes) {
      components.computeIfAbsent(find(parent, box.index()), k -> new ArrayList<>()).add(box);
    }

    var result = new HashSet<TiledPolygon>();
    var asRectangle = 0;
    var asUnion = 0;
    for (var component : components.values()) {
      if (component.size() == 1) {
        result.add(component.getFirst().tiledPolygon());
        continue;
      }
      var merged = merge(component);
      if (merged.polygon().getNumPoints() == 5) asRectangle++;
      else asUnion++;
      result.add(merged);
    }
    log.info(
        "Bbox merge: {} boxes, {} candidate links, {} accepted, {} results"
            + " ({} merged as rectangle, {} as union)",
        boxes.size(),
        links.size(),
        accepted,
        components.size(),
        asRectangle,
        asUnion);
    return result;
  }

  private List<Link> candidateLinks(List<Box> boxes, Map<IntXY, List<Box>> boxesByTile) {
    var tol = edgeTolerancePx;
    var links = new ArrayList<Link>();
    for (var a : boxes) {
      var tile = a.tile();
      var type = a.tiledPolygon().type();
      var size = a.imgSize();
      if (a.touchesRight(tol)) {
        var partA = a.partIn(new Envelope(size - tol - 1, size, -size, 2 * size));
        for (var b : neighbours(boxesByTile, tile, 1, 0)) {
          if (partA == null || !type.equals(b.tiledPolygon().type()) || !b.touchesLeft(tol)) {
            continue;
          }
          var partB = b.partIn(new Envelope(0, tol + 1, -size, 2 * size));
          if (partB == null) continue;
          var score =
              overlapRatio(partA.getMinY(), partA.getMaxY(), partB.getMinY(), partB.getMaxY());
          if (score >= minOverlapRatio && looksLikeOneBox(a, b)) {
            links.add(new Link(Direction.RIGHT, a, b, score));
          }
        }
      }
      if (a.touchesBottom(tol)) {
        var partA = a.partIn(new Envelope(-size, 2 * size, size - tol - 1, size));
        for (var b : neighbours(boxesByTile, tile, 0, 1)) {
          if (partA == null || !type.equals(b.tiledPolygon().type()) || !b.touchesTop(tol)) {
            continue;
          }
          var partB = b.partIn(new Envelope(-size, 2 * size, 0, tol + 1));
          if (partB == null) continue;
          var score =
              overlapRatio(partA.getMinX(), partA.getMaxX(), partB.getMinX(), partB.getMaxX());
          if (score >= minOverlapRatio && looksLikeOneBox(a, b)) {
            links.add(new Link(Direction.DOWN, a, b, score));
          }
        }
      }
      // Diagonal links only connect boxes that both sit on the shared corner.
      // Score 0 so that edge links are always preferred. No fill check: two corner pieces of one
      // box only touch at the corner, their pair alone never fills a rectangle.
      if (a.touchesRight(tol) && a.touchesBottom(tol)) {
        for (var b : neighbours(boxesByTile, tile, 1, 1)) {
          if (type.equals(b.tiledPolygon().type()) && b.touchesLeft(tol) && b.touchesTop(tol)) {
            links.add(new Link(Direction.DOWN_RIGHT, a, b, 0));
          }
        }
      }
      if (a.touchesRight(tol) && a.touchesTop(tol)) {
        for (var b : neighbours(boxesByTile, tile, 1, -1)) {
          if (type.equals(b.tiledPolygon().type()) && b.touchesLeft(tol) && b.touchesBottom(tol)) {
            links.add(new Link(Direction.UP_RIGHT, a, b, 0));
          }
        }
      }
    }
    return links;
  }

  private boolean looksLikeOneBox(Box a, Box b) {
    var union = union(List.of(a, b), anchor(List.of(a, b)));
    return fillRatio(union) >= minFillRatio;
  }

  private static double fillRatio(Geometry geometry) {
    var rectangle = minimumAreaRectangle(geometry);
    return rectangle.getArea() <= 0 ? 0 : geometry.getArea() / rectangle.getArea();
  }

  /**
   * The rectangle of least area enclosing the geometry: one of its sides lies on an edge of the
   * convex hull, so every hull edge is tried. (MinimumDiameter gives the rectangle of least width,
   * which can be tilted and larger; JTS 1.20's MinimumAreaRectangle is not available in 1.19.)
   */
  static Geometry minimumAreaRectangle(Geometry geometry) {
    var hull = geometry.convexHull();
    if (!(hull instanceof Polygon)) return hull;
    var coords = hull.getCoordinates();
    Polygon best = null;
    var bestArea = Double.MAX_VALUE;
    for (int i = 0; i < coords.length - 1; i++) {
      var angle = Math.atan2(coords[i + 1].y - coords[i].y, coords[i + 1].x - coords[i].x);
      var toAxis = AffineTransformation.rotationInstance(-angle);
      var envelope = toAxis.transform(hull).getEnvelopeInternal();
      var area = envelope.getArea();
      if (area < bestArea) {
        bestArea = area;
        best =
            (Polygon)
                AffineTransformation.rotationInstance(angle)
                    .transform(geometryFactory.toGeometry(envelope));
      }
    }
    return best;
  }

  private static List<Box> neighbours(
      Map<IntXY, List<Box>> boxesByTile, IntXY tile, int dx, int dy) {
    return boxesByTile.getOrDefault(new IntXY(tile.x() + dx, tile.y() + dy), List.of());
  }

  /** Overlap of two 1D segments divided by the length of the shorter one. */
  private static double overlapRatio(double minA, double maxA, double minB, double maxB) {
    var overlap = Math.min(maxA, maxB) - Math.max(minA, minB);
    var shortest = Math.min(maxA - minA, maxB - minB);
    if (overlap <= 0 || shortest <= 0) return 0;
    return overlap / shortest;
  }

  private static IntXY anchor(List<Box> boxes) {
    var anchorX = boxes.stream().mapToInt(b -> b.tile().x()).min().orElseThrow();
    var anchorY = boxes.stream().mapToInt(b -> b.tile().y()).min().orElseThrow();
    return new IntXY(anchorX, anchorY);
  }

  /**
   * Unions the original shapes, relative to the anchor tile. Pieces only touch the edge within the
   * tolerance, so a gap of up to 2 * edgeTolerancePx may remain: it is closed with a mitre-joined
   * buffer / negative buffer, which keeps straight edges and sharp corners.
   */
  private Geometry union(List<Box> boxes, IntXY anchor) {
    var shifted = new ArrayList<Geometry>();
    for (var box : boxes) {
      var xOffset = (box.tile().x() - anchor.x()) * (double) box.imgSize();
      var yOffset = (box.tile().y() - anchor.y()) * (double) box.imgSize();
      var geometry = box.tiledPolygon().polygon().copy();
      geometry.apply(AffineTransformation.translationInstance(xOffset, yOffset));
      shifted.add(geometry.buffer(0));
    }
    var union = UnaryUnionOp.union(shifted);
    if (!(union instanceof Polygon)) {
      var mitre =
          new BufferParameters(1, BufferParameters.CAP_FLAT, BufferParameters.JOIN_MITRE, 5);
      var distance = edgeTolerancePx + 1;
      union = BufferOp.bufferOp(BufferOp.bufferOp(union, distance, mitre), -distance, mitre);
    }
    return union;
  }

  private TiledPolygon merge(List<Box> component) {
    var anchor = anchor(component);
    var union = union(component, anchor);
    Geometry merged;
    if (fillRatio(union) >= minFillRatio) {
      merged = minimumAreaRectangle(union);
    } else {
      merged = TopologyPreservingSimplifier.simplify(union, 1);
    }
    if (!(merged instanceof Polygon)) {
      merged = merged.convexHull();
    }
    var first = component.getFirst().tiledPolygon();
    var polygon = (Polygon) merged;
    polygon.setUserData(mergedUserData(component));
    return new TiledPolygon(polygon, first.type(), anchor, first.tilingConf());
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> mergedUserData(List<Box> component) {
    var first = (Map<String, Object>) component.getFirst().tiledPolygon().polygon().getUserData();
    var userData = first == null ? new HashMap<String, Object>() : new HashMap<>(first);
    var filenames = new TreeSet<String>();
    var confidences = new ArrayList<Double>();
    for (var box : component) {
      var data = (Map<String, Object>) box.tiledPolygon().polygon().getUserData();
      if (data == null) continue;
      if (data.get("filename") != null) filenames.add(data.get("filename").toString());
      if (data.get("confidence") instanceof Number confidence) {
        confidences.add(confidence.doubleValue());
      }
    }
    userData.put("n_parts", component.size());
    if (!filenames.isEmpty()) {
      userData.put("filename", filenames.first());
      userData.put("filenames", String.join(",", filenames));
    }
    if (!confidences.isEmpty()) {
      userData.put("confidence", Collections.max(confidences));
      userData.put("confidence_min", Collections.min(confidences));
    }
    return userData;
  }

  private static int find(int[] parent, int i) {
    while (parent[i] != i) {
      parent[i] = parent[parent[i]];
      i = parent[i];
    }
    return i;
  }

  private static void union(int[] parent, int a, int b) {
    parent[find(parent, a)] = find(parent, b);
  }
}
