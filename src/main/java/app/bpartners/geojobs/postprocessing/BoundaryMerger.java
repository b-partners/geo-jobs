package app.bpartners.geojobs.postprocessing;

import static app.bpartners.geojobs.model.geometry.GeometryFactory.geometryFactory;
import static app.bpartners.geojobs.model.geometry.route.ObjectType.*;
import static app.bpartners.geojobs.postprocessing.model.TiledPolygon.toTiledPolygons;
import static java.lang.Runtime.getRuntime;
import static java.util.concurrent.Executors.newFixedThreadPool;
import static java.util.stream.Collectors.toSet;

import app.bpartners.geojobs.model.geometry.IntXY;
import app.bpartners.geojobs.model.geometry.VGG;
import app.bpartners.geojobs.model.geometry.route.PrettyConf;
import app.bpartners.geojobs.model.geometry.route.UnifiedRoute;
import app.bpartners.geojobs.model.geometry.route.UnionConf;
import app.bpartners.geojobs.postprocessing.model.LatLonPolygon;
import app.bpartners.geojobs.postprocessing.model.TiledPolygon;
import app.bpartners.geojobs.postprocessing.model.TilingConf;
import app.bpartners.geojobs.repository.model.detection.DetectableType;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.locationtech.jts.algorithm.MinimumDiameter;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.operation.union.UnaryUnionOp;

@Slf4j
public class BoundaryMerger
    implements BiFunction<Set<TiledPolygon>, DetectableType, Set<LatLonPolygon>> {
  private final TilingConf tilingConf;
  private final UnionConf unionConf;
  private final MergeConf mergeConf;
  private final boolean withOffset;
  private final PolygonPrettier prettier;
  private final BboxBoundaryMerger bboxBoundaryMerger = BboxBoundaryMerger.getDefaultInstance();
  private static final int PARALLELISM = Math.max(1, getRuntime().availableProcessors() / 2);
  private final ExecutorService executorService = newFixedThreadPool(PARALLELISM);

  /**
   * neighbourhoodTileDistance is no longer used: polygons are merged over the whole zone (see
   * parallelMerge). Kept so that the callers do not change.
   */
  public BoundaryMerger(int minAreaThreshold, int neighbourhoodTileDistance, boolean withOffset) {
    this.tilingConf = TilingConf.getDefaultInstance();
    this.unionConf = UnionConf.getDefaultInstance();
    this.mergeConf = MergeConf.getInstance(minAreaThreshold);
    this.prettier = new PolygonPrettier(new PrettyConf(1));
    this.withOffset = withOffset;
  }

  public static TiledPolygon withOffset(TiledPolygon p, IntXY originTile, TilingConf tilingConf) {
    var currentTile = p.originTile();
    var xFactor = currentTile.x() - originTile.x();
    var yFactor = currentTile.y() - originTile.y();
    var imgSize = tilingConf.imgSize();
    var coordinates = p.polygon().getCoordinates();
    if (!coordinates[0].equals(coordinates[coordinates.length - 1])) {
      var clone = new Coordinate[coordinates.length + 1];
      System.arraycopy(coordinates, 0, clone, 0, coordinates.length);
      clone[coordinates.length] = coordinates[0];
      coordinates = clone;
    }
    var polygon =
        geometryFactory.createPolygon(
            Arrays.stream(coordinates)
                .map(c -> new Coordinate(c.x + xFactor * imgSize, c.y + yFactor * imgSize))
                .toArray(Coordinate[]::new));
    polygon.setUserData(p.polygon().getUserData());
    return new TiledPolygon(polygon, p.type(), p.originTile(), p.tilingConf());
  }

  private Set<LatLonPolygon> tombMerge(Set<TiledPolygon> tiledPolygonsWithOffset, IntXY origin) {
    var result = new HashSet<TiledPolygon>();
    var alreadyUnified = new HashSet<Polygon>();
    var progress = 1;
    var size = tiledPolygonsWithOffset.size();
    for (var tp : tiledPolygonsWithOffset) {
      log.info("Progression : {}/{}", progress, size);
      if (alreadyUnified.contains(tp.polygon())) {
        continue;
      }
      var aroundPolygons =
          tiledPolygonsWithOffset.stream()
              .filter(p -> smallestAround(tp, p, mergeConf.minAreaThreshold()))
              .collect(toSet());
      if (!aroundPolygons.isEmpty()) {
        var smallest = new ArrayList<>(aroundPolygons.stream().map(TiledPolygon::polygon).toList());
        smallest.sort(Comparator.comparing(Polygon::getArea));
        var toUnify = smallest.getFirst();
        alreadyUnified.addAll(Set.of(toUnify, tp.polygon()));
        var unified = new UnifiedRoute(Set.of(toUnify, tp.polygon()), unionConf).unified();
        for (var p : unified) {
          var convexHull = p.convexHull();
          var md = new MinimumDiameter(convexHull);
          var polygon = (Polygon) md.getMinimumRectangle();
          polygon.setUserData(p.getUserData());
          result.add(new TiledPolygon(polygon, tp.type(), tp.originTile(), tp.tilingConf()));
        }
      } else {
        result.add(tp);
      }
      progress++;
    }

    var latLonPolygons =
        result.stream().map(tp -> new LatLonPolygon(tp.polygon())).collect(toSet());
    var noSuperposition = noSuperposition(latLonPolygons, mergeConf.iouAllowed());
    return noSuperposition.stream()
        .map(
            ll -> {
              var userData = (Map<String, Object>) ll.polygon().getUserData();
              var label = (String) userData.get("label");
              return new TiledPolygon(ll.polygon(), routeTypeFrom(label), origin, tilingConf);
            })
        .map(TiledPolygon::latLonPolygon)
        .collect(toSet());
  }

  private Set<LatLonPolygon> bboxMerge(Set<TiledPolygon> tileLocalPolygons) {
    var merged = bboxBoundaryMerger.apply(tileLocalPolygons);
    var latLonPolygons =
        merged.stream()
            .map(tp -> tomb.equals(tp.type()) ? resize(tp) : tp)
            .filter(Objects::nonNull)
            .map(TiledPolygon::latLonPolygon)
            .collect(toSet());
    return noSuperposition(latLonPolygons, mergeConf.iouAllowed());
  }

  private boolean smallestAround(TiledPolygon ref, TiledPolygon other, double areaThreshold) {
    var origin = ref.originTile();
    var tile = other.originTile();

    if (other.polygon().getArea() > areaThreshold) {
      return false;
    }

    if (ref.originTile().equals(other.originTile())) {
      return false;
    }
    int dx = Math.abs(tile.x() - origin.x());
    int dy = Math.abs(tile.y() - origin.y());
    var refBoundary = ref.polygon().getBoundary().buffer(10);
    var otherBoundary = other.polygon().getBoundary().buffer(10);
    var intersection = refBoundary.intersection(otherBoundary);
    return (2 > dx && dy < 2) && intersection.getLength() > 100;
  }

  /**
   * Merges the polygons by connected components over the whole zone: two polygons are in the same
   * component when shouldBeMerged links them (directly or through other polygons), and each
   * component is unioned. shouldBeMerged only links polygons whose tiles are at most 1 apart, so
   * only the 3x3 tiles around each tile are read.
   *
   * <p>There is no split into neighbourhoods: before, polygons were grouped in 41x41-tile windows
   * centred on the first polygon of a HashSet, and merged window by window. Pieces on both sides of
   * a window border were never merged, and the borders changed from one run to another (the HashSet
   * order depends on identity hash codes), so did the result. Here polygons are sorted first, and
   * the components do not depend on the order in which the links are found: the result is the same
   * at every run.
   *
   * <p>Two parallel phases on executorService: (1) links, tile by tile; (2) union, component by
   * component, the biggest first.
   */
  private Set<LatLonPolygon> parallelMerge(Set<TiledPolygon> tiledPolygons, IntXY origin) {
    var polygons = new ArrayList<>(tiledPolygons);
    polygons.sort(TILED_POLYGON_ORDER);
    var n = polygons.size();

    var indexesByTile = new HashMap<IntXY, List<Integer>>();
    for (int i = 0; i < n; i++) {
      indexesByTile.computeIfAbsent(polygons.get(i).originTile(), k -> new ArrayList<>()).add(i);
    }
    var tiles = new ArrayList<>(indexesByTile.keySet());
    tiles.sort(Comparator.comparingInt(IntXY::x).thenComparingInt(IntXY::y));
    System.out.printf("[BoundaryMerger] %d polygons in %d tiles%n", n, tiles.size());

    // Phase 1: links. Each pair of polygons is tested once: same tile with j > i, or a neighbour
    // tile after the current one in TILE_ORDER (shouldBeMerged is symmetric).
    var components = new UnionFind(n);
    var bufferedBoundaries = new AtomicReferenceArray<Geometry>(n);
    var linkProgress = new MergeProgress("links", "tiles", tiles.size());
    forEachInParallel(
        tiles,
        tile -> {
          var indexes = indexesByTile.get(tile);
          for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
              var neighbourTile = new IntXY(tile.x() + dx, tile.y() + dy);
              var sameTile = dx == 0 && dy == 0;
              if (!sameTile && TILE_ORDER.compare(neighbourTile, tile) < 0) continue;
              var neighbours = indexesByTile.get(neighbourTile);
              if (neighbours == null) continue;
              for (int i : indexes) {
                for (int j : neighbours) {
                  if (sameTile && j <= i) continue;
                  // Already in the same component: the test could not change it.
                  if (components.connected(i, j)) continue;
                  if (shouldBeMerged(i, j, polygons, bufferedBoundaries)) {
                    components.union(i, j);
                  }
                }
              }
            }
          }
          linkProgress.done(1);
        });

    // Phase 2: union of each component. The root of a component is its smallest index (see
    // UnionFind), whose polygon gives the type and tile of the merged polygons, as the first
    // polygon of the component did before.
    var indexesByRoot = new HashMap<Integer, List<Integer>>();
    for (int i = 0; i < n; i++) {
      indexesByRoot.computeIfAbsent(components.find(i), k -> new ArrayList<>()).add(i);
    }
    var componentList = new ArrayList<>(indexesByRoot.values());
    componentList.sort(
        Comparator.<List<Integer>>comparingInt(List::size)
            .reversed()
            .thenComparingInt(c -> c.get(0)));
    var unionProgress = new MergeProgress("union", "polygons", n);
    // Results stored by component position, then gathered in that order: the set is filled in the
    // same order at every run, so the written file is byte-identical too.
    var mergedByComponent = new AtomicReferenceArray<List<LatLonPolygon>>(componentList.size());
    var positions = new ArrayList<Integer>(componentList.size());
    for (int c = 0; c < componentList.size(); c++) positions.add(c);
    forEachInParallel(
        positions,
        position -> {
          var component = componentList.get(position);
          var representative = polygons.get(component.get(0));
          var polygonsToMerge =
              component.stream().map(i -> polygons.get(i).polygon()).collect(toSet());
          var prettyPolygons = prettier.apply(polygonsToMerge);
          var componentMerged = new ArrayList<LatLonPolygon>();
          for (var p : unionAll(prettyPolygons)) {
            componentMerged.add(
                new TiledPolygon(
                        p,
                        representative.type(),
                        representative.originTile(),
                        representative.tilingConf())
                    .latLonPolygon(origin));
          }
          mergedByComponent.set(position, componentMerged);
          unionProgress.done(component.size());
        });
    var merged = new LinkedHashSet<LatLonPolygon>();
    for (int c = 0; c < componentList.size(); c++) merged.addAll(mergedByComponent.get(c));
    System.out.printf(
        "[BoundaryMerger] %d polygons -> %d components -> %d merged polygons%n",
        n, componentList.size(), merged.size());
    return merged;
  }

  private static final Comparator<IntXY> TILE_ORDER =
      Comparator.comparingInt(IntXY::x).thenComparingInt(IntXY::y);

  // Total order on the input polygons, so that the result does not depend on the order of the
  // input set. Exact duplicates may tie: they give the same union anyway.
  private static final Comparator<TiledPolygon> TILED_POLYGON_ORDER =
      Comparator.comparing(TiledPolygon::originTile, TILE_ORDER)
          .thenComparing(tp -> tp.type().name())
          .thenComparingDouble(tp -> tp.polygon().getEnvelopeInternal().getMinX())
          .thenComparingDouble(tp -> tp.polygon().getEnvelopeInternal().getMinY())
          .thenComparingDouble(tp -> tp.polygon().getEnvelopeInternal().getMaxX())
          .thenComparingDouble(tp -> tp.polygon().getEnvelopeInternal().getMaxY())
          .thenComparingDouble(tp -> tp.polygon().getArea())
          .thenComparingInt(tp -> tp.polygon().getNumPoints());

  /** Runs action on every item with PARALLELISM workers taking the next item as they finish. */
  private <T> void forEachInParallel(List<T> items, Consumer<T> action) {
    var next = new AtomicInteger();
    var workers = new ArrayList<Callable<Void>>();
    for (int w = 0; w < PARALLELISM; w++) {
      workers.add(
          () -> {
            for (int i = next.getAndIncrement(); i < items.size(); i = next.getAndIncrement()) {
              action.accept(items.get(i));
            }
            return null;
          });
    }
    try {
      for (var future : executorService.invokeAll(workers)) {
        future.get();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new RuntimeException(e);
    } catch (ExecutionException e) {
      throw new RuntimeException(e.getCause());
    }
  }

  /**
   * Union-find safe for concurrent union and find (compare-and-set on the parents, path halving). A
   * root is always linked under the smaller root, so the root of a component is its smallest index,
   * whatever the order of the unions.
   */
  private static final class UnionFind {
    private final AtomicIntegerArray parent;

    UnionFind(int n) {
      parent = new AtomicIntegerArray(n);
      for (int i = 0; i < n; i++) parent.set(i, i);
    }

    int find(int x) {
      int p;
      while ((p = parent.get(x)) != x) {
        int grandParent = parent.get(p);
        if (grandParent != p) parent.compareAndSet(x, p, grandParent);
        x = grandParent;
      }
      return x;
    }

    void union(int a, int b) {
      while (true) {
        int rootA = find(a);
        int rootB = find(b);
        if (rootA == rootB) return;
        int small = Math.min(rootA, rootB);
        int big = Math.max(rootA, rootB);
        if (parent.compareAndSet(big, big, small)) return;
      }
    }

    // Components only grow: if true, a and b are and stay connected. A false may be outdated by a
    // concurrent union, then the pair is just tested.
    boolean connected(int a, int b) {
      return find(a) == find(b);
    }
  }

  /** Prints the progress of a phase, at each percent: a bar, units done, elapsed and ETA. */
  private static final class MergeProgress {
    private final String phase;
    private final String unit;
    private final long total;
    private final long start = System.currentTimeMillis();
    private long done;
    private int lastPercent = -1;

    MergeProgress(String phase, String unit, long total) {
      this.phase = phase;
      this.unit = unit;
      this.total = total;
    }

    synchronized void done(long units) {
      done += units;
      var ratio = total == 0 ? 1.0 : (double) done / total;
      var percent = (int) (100 * ratio);
      if (percent == lastPercent) return;
      lastPercent = percent;
      var width = 30;
      var filled = (int) Math.round(ratio * width);
      var elapsed = (System.currentTimeMillis() - start) / 1000;
      var eta = ratio > 0 ? (long) (elapsed / ratio) - elapsed : -1;
      System.out.printf(
          "[BoundaryMerger] %-5s [%s%s] %5.1f%% | %s %d/%d | elapsed %s | remaining ~%s%n",
          phase,
          "#".repeat(filled),
          ".".repeat(width - filled),
          100 * ratio,
          unit,
          done,
          total,
          hms(elapsed),
          eta < 0 ? "?" : hms(eta));
    }

    private static String hms(long s) {
      return String.format("%dh%02dm%02ds", s / 3600, (s % 3600) / 60, s % 60);
    }
  }

  // Same union as UnifiedRoute (each polygon buffered by unionConf.buffer(), then unioned, with the
  // userData of the last polygon), done in one cascaded pass instead of adding the polygons one by
  // one, which is quadratic in the size of the component.
  private Set<Polygon> unionAll(Set<Polygon> toUnify) {
    var buffered = new ArrayList<Geometry>();
    Object userData = null;
    for (Polygon polygon : toUnify) {
      var b = polygon.buffer(unionConf.buffer());
      buffered.add(b instanceof Polygon ? b : b.getGeometryN(0));
      userData = polygon.getUserData();
    }
    var union = UnaryUnionOp.union(buffered);
    var unified = new HashSet<Polygon>();
    if (union == null) return unified;
    for (int i = 0; i < union.getNumGeometries(); i++) {
      if (union.getGeometryN(i) instanceof Polygon p && !p.isEmpty()) {
        p.setUserData(userData);
        unified.add(p);
      }
    }
    return unified;
  }

  // bufferedBoundaries caches, by index in polygons, each polygon's boundary buffered by 50 px
  // (same
  // value for every pair). Shared by the threads: two threads may compute the same value, harmless.
  private boolean shouldBeMerged(
      int baseIndex,
      int otherIndex,
      List<TiledPolygon> polygons,
      AtomicReferenceArray<Geometry> bufferedBoundaries) {
    try {
      var base = polygons.get(baseIndex);
      var other = polygons.get(otherIndex);
      var baseTile = base.originTile();
      var otherTile = other.originTile();
      var basePolygon = base.polygon();
      var otherPolygon = other.polygon();

      if (baseTile.equals(otherTile) && basePolygon.equals(otherPolygon)) return false;

      int dx = Math.abs(otherTile.x() - baseTile.x());
      int dy = Math.abs(otherTile.y() - baseTile.y());
      if (dx > 1 || dy > 1) return false;

      // Same test as distance(...) > 50, but isWithinDistance first compares the envelopes and
      // stops at the first pair of segments closer than 50, instead of computing the exact
      // distance between every pair of segments (44% of the merge time on the ESPACE_VERT sample).
      if (!basePolygon.isWithinDistance(otherPolygon, 50)) return false;

      var refBoundary = bufferedBoundary(baseIndex, basePolygon, bufferedBoundaries);
      var otherBoundary = bufferedBoundary(otherIndex, otherPolygon, bufferedBoundaries);
      var intersection = refBoundary.intersection(otherBoundary);
      return base.type().equals(other.type()) && intersection.getLength() > 200;
    } catch (Exception e) {
      return false;
    }
  }

  private static Geometry bufferedBoundary(
      int index, Polygon polygon, AtomicReferenceArray<Geometry> bufferedBoundaries) {
    var cached = bufferedBoundaries.get(index);
    if (cached == null) {
      cached = polygon.getBoundary().buffer(50);
      bufferedBoundaries.set(index, cached);
    }
    return cached;
  }

  private TiledPolygon resize(TiledPolygon tile) {
    var polygon = tile.polygon();
    final double PAIR_WIDTH = 120;
    final double PAIR_HEIGHT = 100;
    final double REDUCED_WIDTH = 100;
    final double REDUCED_HEIGHT = 50;
    final double SIZE_THRESHOLD_WIDTH = 110;
    final double SIZE_THRESHOLD_HEIGHT = 110;

    if (polygon.getArea() < 2500) {
      return null;
    }
    Coordinate center = polygon.getCentroid().getCoordinate();

    Envelope envelope = polygon.getEnvelopeInternal();

    boolean isVertical = envelope.getHeight() > envelope.getWidth();

    double targetWidth, targetHeight;
    if (envelope.getWidth() > SIZE_THRESHOLD_WIDTH
        && envelope.getHeight() > SIZE_THRESHOLD_HEIGHT) {
      targetWidth = isVertical ? PAIR_HEIGHT : PAIR_WIDTH;
      targetHeight = isVertical ? PAIR_WIDTH : PAIR_HEIGHT;
    } else {
      targetWidth = isVertical ? REDUCED_HEIGHT : REDUCED_WIDTH;
      targetHeight = isVertical ? REDUCED_WIDTH : REDUCED_HEIGHT;
    }

    double minX = center.x - targetWidth / 2;
    double minY = center.y - targetHeight / 2;

    Coordinate[] coords =
        new Coordinate[] {
          new Coordinate(minX, minY),
          new Coordinate(minX + targetWidth, minY),
          new Coordinate(minX + targetWidth, minY + targetHeight),
          new Coordinate(minX, minY + targetHeight),
          new Coordinate(minX, minY)
        };

    Polygon resized = geometryFactory.createPolygon(coords);
    resized.setUserData(polygon.getUserData());
    return new TiledPolygon(resized, tile.type(), tile.originTile(), tile.tilingConf());
  }

  public static Set<LatLonPolygon> noSuperposition(
      Set<LatLonPolygon> polygons, double maxAllowedIoU) {
    Map<LatLonPolygon, Boolean> isSuperposedByBiggerPolygon = new HashMap<>();
    var asList = new ArrayList<>(polygons);
    for (int i = 0; i < asList.size(); i++) {
      var pi = asList.get(i);
      var pip = pi.polygon();
      for (int j = i + 1; j < asList.size(); j++) {
        var pj = asList.get(j);
        var pjp = pj.polygon();
        // Disjoint envelopes cannot overlap: skip the intersection. A null envelope (not built by
        // JTS) is not skipped.
        var pie = pip.getEnvelopeInternal();
        var pje = pjp.getEnvelopeInternal();
        if (pie != null && pje != null && !pie.intersects(pje)) {
          continue;
        }
        if (pip.getArea() < pjp.getArea()) {
          if (isSuperposed(pip, pjp, maxAllowedIoU)) {
            isSuperposedByBiggerPolygon.put(pi, true);
          }
        } else {
          if (isSuperposed(pjp, pip, maxAllowedIoU)) {
            isSuperposedByBiggerPolygon.put(pj, true);
          }
        }
      }
    }

    Set<LatLonPolygon> res = new HashSet<>();
    for (var p : polygons) {
      if (!isSuperposedByBiggerPolygon.getOrDefault(p, false)) {
        res.add(p);
      }
    }
    return res;
  }

  private static boolean isSuperposed(Polygon smallP, Polygon bigP, double maxAllowedIoU) {
    try {
      var inter = smallP.intersection(bigP);
      return inter.getArea() / smallP.getArea() > maxAllowedIoU;
    } catch (Exception e) {
      return false;
    }
  }

  public static Set<LatLonPolygon> invert(Set<LatLonPolygon> noSuperpositionPolygons) {
    return noSuperpositionPolygons.stream()
        .map(
            p -> {
              var source = p.polygon();
              var shell = invertRing(source.getExteriorRing().getCoordinates());
              var holes = new LinearRing[source.getNumInteriorRing()];
              for (int i = 0; i < holes.length; i++) {
                holes[i] = invertRing(source.getInteriorRingN(i).getCoordinates());
              }
              var polygon = geometryFactory.createPolygon(shell, holes);
              polygon.setUserData(source.getUserData());
              return new LatLonPolygon(polygon);
            })
        .collect(toSet());
  }

  private static LinearRing invertRing(Coordinate[] ringCoordinates) {
    var coords =
        Arrays.stream(ringCoordinates)
            .map(c -> new Coordinate(c.y, c.x))
            .toArray(Coordinate[]::new);
    var initialLength = coords.length;
    if (initialLength != 0 && !coords[0].equals(coords[initialLength - 1])) {
      coords = Arrays.copyOf(coords, initialLength + 1);
      coords[initialLength] = coords[0];
    }
    return geometryFactory.createLinearRing(coords);
  }

  public Set<TiledPolygon> apply(VGG vgg) {
    var toUnify =
        toTiledPolygons(TilingConf.getDefaultInstance(), vgg, false).stream()
            .filter(t -> !t.type().name().contains("revetement"))
            .collect(toSet());
    var origin = IntXY.defaultOrigin();
    return parallelMerge(toUnify, origin).stream()
        .map(latLon -> latLon.tiledPolygon(TilingConf.getDefaultInstance(), origin))
        .collect(toSet());
  }

  @Override
  public Set<LatLonPolygon> apply(Set<TiledPolygon> tiledPolygons, DetectableType detectableType) {
    if (tiledPolygons.isEmpty()) {
      return Set.of();
    }
    // Smallest x and y of the tiles, not the tile of the first polygon of the set: the set order
    // changes from one run to another, and so did the offset coordinates (truncated to int pixels
    // when converted back to lat/lon). With this origin, offsets are >= 0 and always the same.
    var origin =
        new IntXY(
            tiledPolygons.stream().mapToInt(tp -> tp.originTile().x()).min().orElseThrow(),
            tiledPolygons.stream().mapToInt(tp -> tp.originTile().y()).min().orElseThrow());
    var tiledPolygonsWithOffset =
        withOffset
            ? tiledPolygons.stream()
                .map(tile -> withOffset(tile, origin, tilingConf))
                .collect(toSet())
            : tiledPolygons;
    return switch (detectableType) {
      case TOMBE, PASSAGE_PIETON, PISCINE ->
          withOffset ? bboxMerge(tiledPolygons) : tombMerge(tiledPolygonsWithOffset, origin);
      default -> parallelMerge(tiledPolygonsWithOffset, origin);
    };
  }
}
