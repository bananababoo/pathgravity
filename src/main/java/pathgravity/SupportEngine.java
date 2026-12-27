package pathgravity;

import java.util.*;

/**
 * Path-budget support model (pure Java, no Bukkit).
 *
 * A cell that is solid but not tracked is a SOURCE (terrain holds BUDGET). Tracked cells are player blocks.
 * Entering block b from neighbour n costs  C[dir] / (1 + K * (solidFaces(b) - 1)),
 *   dir = UP when n is below b, HANG when n is above b, SIDE otherwise.
 * support(b) = max over neighbours n of ( support(n) - cost(n -> b) ).  A block stands while support > 0.
 *
 * Every hop strictly lowers support, so nothing can hold itself up in a loop; the answer is unique,
 * independent of update order, and adding a block never weakens any other block.
 *
 * Special cases are all expressed as local rules that keep that property:
 *   source(): what an untracked cell offers (terrain / nothing / "1 from below" / bubble column)
 *   sideFactor(): multiplies the cost of SIDE entry into a block (soul sand)
 *   fixed(): a tracked block with a guaranteed minimum support (active conduit, heated cooking pot)
 */
public final class SupportEngine {

    public static final int NONE = 0, TERRAIN = 1, INERT = 2, FLOOR = 3, BUBBLE = 4;

    /** World access. */
    public interface Grid {
        /** Counts toward solidFaces and can hold a tracked block. False for unloaded areas. */
        boolean solid(int x, int y, int z);
        /** What an UNTRACKED cell offers. TERRAIN: budget. INERT: nothing. FLOOR: support 1 to a block above it. BUBBLE: cfg.bubble to a block above it. */
        default int source(int x, int y, int z) { return solid(x, y, z) ? TERRAIN : NONE; }
        /** Multiplier on SIDE entry cost into this block (soul sand = 5). */
        default double sideFactor(int x, int y, int z) { return 1; }
        /** Guaranteed support of a tracked block, or NaN. */
        default double fixed(int x, int y, int z) { return Double.NaN; }
    }

    /** Called when a block must fall. The implementation MUST make solid(x,y,z) false before returning. */
    public interface FallHandler {
        void fall(int x, int y, int z, double support);
        default boolean canFall(int x, int y, int z) { return true; }
    }

    /** Optional observer (crack visuals). */
    public interface Listener {
        void changed(int x, int y, int z, double support);
        void cleared(int x, int y, int z);
    }

    public static final class Config {
        public double budget = 1000, side = 250, upRatio = 3, hangRatio = 1, k = 1, bubble = 650, floor = 1;
        /** Sideways hop discount (0..<1) when the block continues on the far side of the target (held from both sides). */
        public double clamp = 0.3;
        /** Sideways hop discount (0..<1) when the supplying block itself rests on a solid block (propped from below). */
        public double prop = 0.5;
        /** dy = (supporting neighbour).y - (supported block).y */
        double cost(int dy) { return dy == -1 ? side / upRatio : dy == 1 ? side / hangRatio : side; }
    }

    static final class Node { double s = Double.NEGATIVE_INFINITY; long parent = Long.MIN_VALUE; }

    static final int[][] D = {{0, -1, 0}, {0, 1, 0}, {1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}};

    public final Config cfg;
    private final Grid grid;
    private final FallHandler onFall;
    public Listener listener;
    private final HashMap<Long, Node> nodes = new HashMap<>();
    public long relaxations = 0;

    public SupportEngine(Grid grid, Config cfg, FallHandler onFall) { this.grid = grid; this.cfg = cfg; this.onFall = onFall; }

    // ---- key packing: x 26 bits | z 26 bits | y 12 bits (y + 2048) ----
    public static long key(int x, int y, int z) { return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | ((y + 2048) & 0xFFF); }
    public static int kx(long k) { return (int) (k >> 38); }
    public static int ky(long k) { return (int) (k & 0xFFF) - 2048; }
    public static int kz(long k) { long z = (k >> 12) & 0x3FFFFFFL; if ((z & 0x2000000L) != 0) z |= ~0x3FFFFFFL; return (int) z; }
    static long nb(long k, int i) { return key(kx(k) + D[i][0], ky(k) + D[i][1], kz(k) + D[i][2]); }

    // ---- queries ----
    public boolean isTracked(long k) { return nodes.containsKey(k); }
    public int trackedCount() { return nodes.size(); }
    public Collection<Long> trackedKeys() { return new ArrayList<>(nodes.keySet()); }
    public double support(long k) { Node n = nodes.get(k); return n == null ? Double.NaN : n.s; }
    public long parent(long k) { Node n = nodes.get(k); return n == null ? Long.MIN_VALUE : n.parent; }
    boolean solidKey(long k) { return grid.solid(kx(k), ky(k), kz(k)); }
    int solidFaces(long k) { int c = 0; for (int i = 0; i < 6; i++) if (solidKey(nb(k, i))) c++; return c; }

    /** Cost of passing support from neighbour n into b (dy = n.y - b.y). Depends only on local geometry, never on support values. */
    double cost(long b, long n, int dy) {
        double c = cfg.cost(dy) / (1 + cfg.k * Math.max(0, solidFaces(b) - 1));
        if (dy == 0) {
            c *= grid.sideFactor(kx(b), ky(b), kz(b));
            if (cfg.clamp > 0 && solidKey(key(2 * kx(b) - kx(n), ky(b), 2 * kz(b) - kz(n)))) c *= 1 - cfg.clamp;   // far side of b is solid too
            if (cfg.prop > 0 && solidKey(key(kx(n), ky(n) - 1, kz(n)))) c *= 1 - cfg.prop;                      // n rests on something
        }
        return c;
    }

    /** Support that block b would get from neighbour n (dy = n.y - b.y), or -inf. */
    private double candidate(long b, long n, int dy) {
        Node nn = nodes.get(n);
        if (nn != null) return solidKey(n) ? nn.s - cost(b, n, dy) : Double.NEGATIVE_INFINITY;
        switch (grid.source(kx(n), ky(n), kz(n))) {
            case TERRAIN: return cfg.budget - cost(b, n, dy);
            case FLOOR:   return dy == -1 ? cfg.floor : Double.NEGATIVE_INFINITY;
            case BUBBLE:  return dy == -1 ? cfg.bubble - cost(b, n, dy) : Double.NEGATIVE_INFINITY;
            default:      return Double.NEGATIVE_INFINITY;
        }
    }

    // ---- public edits ----
    /** A player block was placed at (x,y,z) (grid already shows it as solid). Also use to start tracking an existing block. */
    public void placed(int x, int y, int z) { placedBatch(Collections.singletonList(key(x, y, z))); }

    /**
     * Several player blocks appeared at once. They are all registered first and evaluated together, so the order they are
     * listed in cannot make one of them fall just because the block holding it up was processed later.
     */
    public void placedBatch(Collection<Long> ks) {
        Set<Long> inval = new HashSet<>(), r = new HashSet<>();
        for (long k : ks) { if (nodes.containsKey(k)) inval.add(k); nodes.put(k, new Node()); r.add(k); }   // fresh node: a stale value would be phantom support
        for (long k : ks) for (int i = 0; i < 6; i++) { long n = nb(k, i); if (nodes.containsKey(n)) r.add(n); }
        collapse(update(inval, r));      // inval: anything hanging off an old value at the same spot is recomputed too
    }

    /**
     * Stop tracking these positions and re-evaluate their neighbours. Use when a block was removed (grid now
     * non-solid), OR when a block that is still there stopped being a player block (became terrain / inert).
     */
    public void removed(int x, int y, int z) { removedBatch(Collections.singletonList(key(x, y, z))); }
    public void removedBatch(Collection<Long> gone) { collapse(removeInternal(gone)); }

    /** Recompute these tracked blocks (their rules changed, e.g. a heat source), without removing anything. */
    public void refresh(Collection<Long> keys) {
        Set<Long> t = new HashSet<>(); for (long k : keys) if (nodes.containsKey(k)) t.add(k);
        Set<Long> r = new HashSet<>(t); for (long k : t) for (int i = 0; i < 6; i++) { long n = nb(k, i); if (nodes.containsKey(n)) r.add(n); }
        collapse(update(t, r));
    }

    /** Pistons: blocks moved old -> new. Tracked blocks keep being tracked at their new position. */
    public void relocate(Map<Long, Long> moves) {
        Set<Long> moved = new HashSet<>();
        for (Map.Entry<Long, Long> e : moves.entrySet()) if (nodes.remove(e.getKey()) != null) moved.add(e.getValue());
        for (long n : moved) nodes.put(n, new Node());
        Set<Long> inval = new HashSet<>(), improve = new HashSet<>(moved);
        for (long o : moves.keySet()) for (int i = 0; i < 6; i++) { long n = nb(o, i); if (nodes.containsKey(n) && !moved.contains(n)) inval.add(n); }
        for (long nw : moves.values()) for (int i = 0; i < 6; i++) { long n = nb(nw, i); if (nodes.containsKey(n)) improve.add(n); }
        for (long o : moves.keySet()) if (listener != null) listener.cleared(kx(o), ky(o), kz(o));
        collapse(update(inval, improve));
    }

    /** Register blocks that were loaded from storage and compute their support. No collapse is triggered. */
    public void load(Collection<Long> keys) {
        Set<Long> r = new HashSet<>();
        for (long k : keys) { nodes.put(k, new Node()); r.add(k); }
        update(r, Collections.emptySet());
    }

    /** Forget blocks (chunk unloaded). */
    public void unload(Collection<Long> keys) { for (long k : keys) nodes.remove(k); }

    /** Drop everything that is unsupported right now (used after bulk loading). */
    public void settle() { collapse(new HashSet<>(nodes.keySet())); }

    /** Recompute every tracked block from scratch (after config changes). No collapse. */
    public void recomputeAll() { update(new HashSet<>(nodes.keySet()), Collections.emptySet()); }

    // ---- internals ----
    private Set<Long> removeInternal(Collection<Long> gone) {
        Set<Long> goneSet = new HashSet<>(gone);
        for (long g : goneSet) { if (nodes.remove(g) != null && listener != null) listener.cleared(kx(g), ky(g), kz(g)); }
        Set<Long> inval = new HashSet<>();
        for (long g : goneSet) for (int i = 0; i < 6; i++) { long n = nb(g, i); if (nodes.containsKey(n)) inval.add(n); }
        return update(inval, Collections.emptySet());
    }

    /**
     * inval: blocks whose support may have dropped. They and everything hanging off them (via parent pointers) are reset.
     * improve: blocks whose entry cost / offers may have improved. Re-evaluated, never lowered.
     * Returns every block whose value was reset or changed.
     */
    private Set<Long> update(Set<Long> inval, Set<Long> improve) {
        Set<Long> I = new HashSet<>(inval);
        ArrayDeque<Long> st = new ArrayDeque<>(I);
        while (!st.isEmpty()) {
            long x = st.pop();
            for (int i = 0; i < 6; i++) {
                long y = nb(x, i); Node ny = nodes.get(y);
                if (ny != null && ny.parent == x && !I.contains(y)) { I.add(y); st.push(y); }
            }
        }
        Set<Long> touched = new HashSet<>(I); touched.addAll(improve);
        PriorityQueue<double[]> heap = new PriorityQueue<>((a, b) -> Double.compare(b[0], a[0]));
        ArrayList<Long> keysByIdx = new ArrayList<>();
        for (long x : I) { Node n = nodes.get(x); if (n != null) { n.s = Double.NEGATIVE_INFINITY; n.parent = Long.MIN_VALUE; } }
        for (long x : touched) {
            Node n = nodes.get(x); if (n == null) continue;
            double best = n.s; long bp = n.parent;
            double f = grid.fixed(kx(x), ky(x), kz(x));
            if (!Double.isNaN(f) && f > best) { best = f; bp = Long.MIN_VALUE; }
            for (int i = 0; i < 6; i++) {
                long m = nb(x, i); double c = candidate(x, m, D[i][1]);
                if (c > best) { best = c; bp = m; }
            }
            n.s = best; n.parent = bp;
            if (best > Double.NEGATIVE_INFINITY) { keysByIdx.add(x); heap.add(new double[]{best, keysByIdx.size() - 1}); }
        }
        while (!heap.isEmpty()) {
            double[] e = heap.poll(); long k = keysByIdx.get((int) e[1]); Node nk = nodes.get(k);
            if (nk == null || e[0] < nk.s) continue; relaxations++;
            for (int i = 0; i < 6; i++) {
                long y = nb(k, i); Node ny = nodes.get(y); if (ny == null || !solidKey(y)) continue;
                double c = nk.s - cost(y, k, -D[i][1]);         // supporter k sits at y - D[i], so dy = -D[i][1]
                if (c > ny.s) { ny.s = c; ny.parent = k; touched.add(y); keysByIdx.add(y); heap.add(new double[]{c, keysByIdx.size() - 1}); }
            }
        }
        if (listener != null) for (long x : touched) { Node n = nodes.get(x); if (n != null) listener.changed(kx(x), ky(x), kz(x), n.s); }
        return touched;
    }

    private void collapse(Set<Long> touched) {
        for (int guard = 0; guard < 100000; guard++) {
            ArrayList<Long> fall = new ArrayList<>(), stale = new ArrayList<>();
            for (long k : touched) {
                Node n = nodes.get(k); if (n == null) continue;
                if (!solidKey(k)) stale.add(k);                       // block vanished without us being told: self-heal
                else if (!(n.s > 0) && onFall.canFall(kx(k), ky(k), kz(k))) fall.add(k);
            }
            if (fall.isEmpty() && stale.isEmpty()) return;
            for (long k : fall) onFall.fall(kx(k), ky(k), kz(k), nodes.get(k).s);
            ArrayList<Long> gone = new ArrayList<>(stale);
            for (long k : fall) if (!solidKey(k)) gone.add(k);      // a drop that failed leaves the block standing: keep tracking it (never turn it into terrain)
            if (gone.isEmpty()) return;
            touched = removeInternal(gone);
        }
    }
}