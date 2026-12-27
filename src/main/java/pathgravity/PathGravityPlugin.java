package pathgravity;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.BlockSupport;
import org.bukkit.block.Conduit;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.Levelled;
import org.bukkit.block.data.Lightable;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.BubbleColumn;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.FallingBlock;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Path-budget gravity for Paper, with the special cases of the original Specialization gravity system.
 * NOT Folia-safe: all state lives on the main thread.
 */
public final class PathGravityPlugin extends JavaPlugin implements Listener {

    private static PathGravityPlugin instance;
    public static PathGravityPlugin get() { return instance; }

    private static final String FALL_TAG = "pathgravity_fall";

    /** Vanilla gravity blocks and similar: their falling entities keep vanilla drop behaviour. */
    private static final Set<Material> GRAVITY_IGNORED = EnumSet.of(
            Material.SAND, Material.GRAVEL, Material.SUGAR_CANE, Material.CACTUS, Material.SUSPICIOUS_GRAVEL, Material.SUSPICIOUS_SAND,
            Material.ANVIL, Material.CHIPPED_ANVIL, Material.DAMAGED_ANVIL,
            Material.BLACK_CONCRETE_POWDER, Material.BLUE_CONCRETE_POWDER, Material.BROWN_CONCRETE_POWDER, Material.CYAN_CONCRETE_POWDER,
            Material.GRAY_CONCRETE_POWDER, Material.GREEN_CONCRETE_POWDER, Material.LIGHT_BLUE_CONCRETE_POWDER, Material.LIGHT_GRAY_CONCRETE_POWDER,
            Material.LIME_CONCRETE_POWDER, Material.MAGENTA_CONCRETE_POWDER, Material.ORANGE_CONCRETE_POWDER, Material.PINK_CONCRETE_POWDER,
            Material.PURPLE_CONCRETE_POWDER, Material.RED_CONCRETE_POWDER, Material.WHITE_CONCRETE_POWDER, Material.YELLOW_CONCRETE_POWDER);
    /** Materials that are tracked but never fall when unsupported. */
    private static final Set<Material> NEVER_FALL = EnumSet.of(Material.BAMBOO, Material.FROGSPAWN, Material.LILY_PAD, Material.FIRE);
    private static final Set<Material> SOLID_ENOUGH = EnumSet.noneOf(Material.class);

    private NamespacedKey blocksKey, inertKey;
    private final Map<UUID, WorldState> worlds = new HashMap<>();
    private final Set<UUID> viewers = new HashSet<>();
    private Set<String> enabledWorlds = new HashSet<>();
    private boolean dropWhenUnsupportedLanding;
    private double crackThreshold;
    private boolean saplingCancelBonemeal; private double saplingMultiplier;

    // ---------------------------------------------------------------- per-world state
    private final class WorldState implements SupportEngine.Grid, SupportEngine.FallHandler, SupportEngine.Listener {
        final World world; final SupportEngine engine; final Set<Long> dirtyChunks = new HashSet<>();
        /** Blocks that appeared this tick and are tracked together next tick (key -> action to run just before tracking). Until then they are solid but offer no support, so they can't pose as terrain. */
        final Map<Long, Runnable> pendingTrack = new LinkedHashMap<>();
        final Map<Long, Runnable> afterTrack = new HashMap<>();
        final Set<Long> noFall = new HashSet<>();      // landed blocks that should break instead of falling again if they turn out unsupported
        boolean flushScheduled;
        final Set<Long> inert = new HashSet<>();      // generated, solid, but structurally useless
        final Set<Long> cracked = new HashSet<>();
        final Set<Long> physicsPending = new HashSet<>(); boolean physicsScheduled;
        List<Long> sweepList = new ArrayList<>(); int sweepAt = 0;

        WorldState(World w) { world = w; engine = new SupportEngine(this, readConfig(), this); engine.listener = this; }

        // ---- Grid
        @Override public boolean solid(int x, int y, int z) {
            if (y < world.getMinHeight() || y >= world.getMaxHeight() || !world.isChunkLoaded(x >> 4, z >> 4)) return false;
            return solidEnough(world.getBlockAt(x, y, z));
        }
        @Override public int source(int x, int y, int z) {
            if (y < world.getMinHeight() || y >= world.getMaxHeight() || !world.isChunkLoaded(x >> 4, z >> 4)) return SupportEngine.NONE;
            Block b = world.getBlockAt(x, y, z); Material m = b.getType();
            if (m == Material.BUBBLE_COLUMN) return b.getBlockData() instanceof BubbleColumn bc && !bc.isDrag() ? SupportEngine.BUBBLE : SupportEngine.NONE;
            if (!solidEnough(b)) return SupportEngine.NONE;
            if (pendingTrack.containsKey(SupportEngine.key(x, y, z))) return SupportEngine.INERT;
            if (m == Material.FROSTED_ICE) return SupportEngine.FLOOR;
            if (inert.contains(SupportEngine.key(x, y, z))) return m == Material.ICE ? SupportEngine.FLOOR : SupportEngine.INERT;
            return SupportEngine.TERRAIN;
        }
        @Override public double sideFactor(int x, int y, int z) { return world.getBlockAt(x, y, z).getType() == Material.SOUL_SAND ? 5.0 : 1.0; }
        @Override public double fixed(int x, int y, int z) {
            Block b = world.getBlockAt(x, y, z); double best = Double.NaN;
            if (b.getType() == Material.CONDUIT && b.getState() instanceof Conduit c && c.isActive()) best = 1;
            for (GravityRule r : PathGravityApi.RULES) { double v = r.fixedSupport(b); if (!Double.isNaN(v) && (Double.isNaN(best) || v > best)) best = v; }
            return best;
        }
        // ---- FallHandler
        @Override public boolean canFall(int x, int y, int z) { return !NEVER_FALL.contains(world.getBlockAt(x, y, z).getType()); }
        @Override public void fall(int x, int y, int z, double s) {
            try { fallBlock(this, x, y, z); }
            catch (Throwable t) { getLogger().log(java.util.logging.Level.SEVERE, "PathGravity: failed to drop block at " + world.getName() + " " + x + "," + y + "," + z + " (support " + s + ")", t); }
        }
        // ---- Listener (crack visuals)
        @Override public void changed(int x, int y, int z, double s) {
            if (crackThreshold <= 0) return; long k = SupportEngine.key(x, y, z);
            if (s > 0 && s <= crackThreshold) { cracked.add(k); sendCrack(this, x, y, z, (float) (1.0 - s / crackThreshold)); }
            else if (cracked.remove(k)) sendCrack(this, x, y, z, 0f);
        }
        @Override public void cleared(int x, int y, int z) { if (cracked.remove(SupportEngine.key(x, y, z))) sendCrack(this, x, y, z, 0f); }
    }

    private void sendCrack(WorldState ws, int x, int y, int z, float progress) {
        Location l = new Location(ws.world, x, y, z);
        for (Player p : ws.world.getNearbyPlayers(l, 48)) p.sendBlockDamage(l, progress);
    }

    // ---------------------------------------------------------------- lifecycle
    @Override public void onEnable() {
        instance = this; saveDefaultConfig(); blocksKey = new NamespacedKey(this, "blocks"); inertKey = new NamespacedKey(this, "inert");
        buildSolidSet(); loadSettings();
        getServer().getPluginManager().registerEvents(this, this);
        for (World w : getServer().getWorlds()) for (Chunk c : w.getLoadedChunks()) loadChunk(c);
        getServer().getScheduler().runTaskTimer(this, this::flushDirty, 600L, 600L);
        getServer().getScheduler().runTaskTimer(this, this::tickViewers, 5L, 5L);
        getServer().getScheduler().runTaskTimer(this, this::sweep, 40L, 20L);
    }

    @Override public void onDisable() {
        flushDirty();
        for (World w : getServer().getWorlds()) { WorldState ws = worlds.get(w.getUID()); if (ws != null) for (Chunk c : w.getLoadedChunks()) saveChunk(ws, c); }
        worlds.clear(); instance = null;
    }

    private static void buildSolidSet() {
        SOLID_ENOUGH.clear();
        for (Material mat : Material.values()) {
            if (!mat.isBlock() || mat.isLegacy()) continue;
            BlockData data = mat.createBlockData();
            if ((mat.isSolid() || data.isFaceSturdy(BlockFace.UP, BlockSupport.CENTER)) && mat != Material.MOVING_PISTON) SOLID_ENOUGH.add(mat);
        }
        SOLID_ENOUGH.addAll(Set.of(Material.POWDER_SNOW, Material.WEEPING_VINES, Material.WEEPING_VINES_PLANT,
                Material.TWISTING_VINES, Material.TWISTING_VINES_PLANT, Material.SUGAR_CANE, Material.LADDER));
    }

    private SupportEngine.Config readConfig() {
        SupportEngine.Config c = new SupportEngine.Config(); var f = getConfig();
        c.budget = f.getDouble("budget", 1000); c.side = f.getDouble("side", 250);
        c.upRatio = f.getDouble("up-ratio", 3); c.hangRatio = f.getDouble("hang-ratio", 1); c.k = f.getDouble("k", 1);
        c.clamp = f.getDouble("clamp", 0.3); c.prop = f.getDouble("prop", 0.5);
        c.bubble = f.getDouble("bubble-column-support", 650); c.floor = f.getDouble("ice-floor-support", 1);
        return c;
    }
    private void loadSettings() {
        var f = getConfig();
        enabledWorlds = new HashSet<>(f.getStringList("worlds"));
        dropWhenUnsupportedLanding = f.getBoolean("drop-items-when-landing-unsupported", true);
        crackThreshold = f.getDouble("crack-threshold", 60);
        saplingCancelBonemeal = f.getBoolean("saplings.cancel-bonemeal", true);
        saplingMultiplier = f.getDouble("saplings.growth-multiplier", 1.0);
    }
    private boolean active(World w) { return enabledWorlds.isEmpty() || enabledWorlds.contains(w.getName()); }
    private WorldState state(World w) { return active(w) ? worlds.computeIfAbsent(w.getUID(), id -> new WorldState(w)) : null; }
    private WorldState state(Block b) { return state(b.getWorld()); }
    private void later(Runnable r) { getServer().getScheduler().runTask(this, r); }
    private void later(Runnable r, long ticks) { getServer().getScheduler().runTaskLater(this, r, ticks); }

    // ---------------------------------------------------------------- "solid enough" (same rules as the old Gravity.isBlockSolidEnough)
    boolean solidEnough(Block b) { return solidEnough(b.getType(), b); }
    boolean solidEnough(Material m, Block ctx) {
        if (m == Material.BIG_DRIPLEAF_STEM) {
            Material up = ctx.getRelative(BlockFace.UP).getType();
            if (up == Material.BIG_DRIPLEAF_STEM || up == Material.BIG_DRIPLEAF) return true;
        }
        if (SOLID_ENOUGH.contains(m)) return true;
        for (GravityRule r : PathGravityApi.RULES) if (r.solid(ctx)) return true;
        return false;
    }

    // ---------------------------------------------------------------- tracking helpers
    private static long keyOf(Block b) { return SupportEngine.key(b.getX(), b.getY(), b.getZ()); }

    private void trackLater(Block b) { queueTrack(b, false, null, null); }

    /**
     * Track a block that just appeared, one tick from now, TOGETHER with every other block that appeared in the same tick.
     * Tracking them in one batch means the order can't matter (a block is never judged before the block holding it up is registered),
     * and until then they offer no support, so a just-landed block can't pass for terrain.
     * pre runs just before tracking (e.g. waterlogging); post runs afterwards.
     */
    private void queueTrack(Block b, boolean landing, Runnable pre, Runnable post) {
        WorldState ws = state(b); if (ws == null) return; long k = keyOf(b);
        ws.pendingTrack.put(k, pre); if (post != null) ws.afterTrack.put(k, post); if (landing) ws.noFall.add(k);
        if (!ws.flushScheduled) { ws.flushScheduled = true; later(() -> flushTrack(ws)); }
    }

    private void flushTrack(WorldState ws) {
        ws.flushScheduled = false;
        Map<Long, Runnable> batch = new LinkedHashMap<>(ws.pendingTrack), posts = new HashMap<>(ws.afterTrack); ws.afterTrack.clear();
        List<Long> keys = new ArrayList<>();
        try {
            for (var en : batch.entrySet()) if (en.getValue() != null) { try { en.getValue().run(); } catch (RuntimeException ex) { getLogger().log(java.util.logging.Level.WARNING, "PathGravity pre-track action failed", ex); } }
            ws.pendingTrack.keySet().removeAll(batch.keySet());
            for (long k : batch.keySet()) {
                Block b = ws.world.getBlockAt(SupportEngine.kx(k), SupportEngine.ky(k), SupportEngine.kz(k));
                if (!solidEnough(b) || b.getType() == Material.FROSTED_ICE) continue;
                ws.inert.remove(k); markDirty(ws, b.getX(), b.getZ()); keys.add(k);
                if (b.getBlockData() instanceof Bed bed) {
                    Block other = bed.getPart() == Bed.Part.FOOT ? b.getRelative(bed.getFacing()) : b.getRelative(bed.getFacing().getOppositeFace());
                    if (solidEnough(other) && !keys.contains(keyOf(other))) { ws.inert.remove(keyOf(other)); keys.add(keyOf(other)); }
                }
            }
            if (!keys.isEmpty()) ws.engine.placedBatch(keys);
        } finally { ws.noFall.removeAll(batch.keySet()); }
        for (long k : batch.keySet()) { Runnable r = posts.get(k); if (r != null) r.run(); }
    }

    /** A player block appeared here (placement, growth, landing, ...). */
    void trackPlaced(Block b) {
        WorldState ws = state(b); if (ws == null || !solidEnough(b) || b.getType() == Material.FROSTED_ICE) return;
        ws.inert.remove(keyOf(b)); markDirty(ws, b.getX(), b.getZ());
        ws.engine.placed(b.getX(), b.getY(), b.getZ());
        if (b.getBlockData() instanceof Bed bed) {
            Block other = bed.getPart() == Bed.Part.FOOT ? b.getRelative(bed.getFacing()) : b.getRelative(bed.getFacing().getOppositeFace());
            if (solidEnough(other)) { ws.inert.remove(keyOf(other)); markDirty(ws, other.getX(), other.getZ()); ws.engine.placed(other.getX(), other.getY(), other.getZ()); }
        }
    }

    /** Blocks at these keys are gone (or should be): untrack and re-evaluate neighbours. Skips any that are still solid. */
    private void removedAt(World w, Collection<Long> keys) {
        WorldState ws = state(w); if (ws == null) return;
        List<Long> gone = new ArrayList<>();
        for (long k : keys) {
            int x = SupportEngine.kx(k), y = SupportEngine.ky(k), z = SupportEngine.kz(k);
            if (!w.isChunkLoaded(x >> 4, z >> 4) || solidEnough(w.getBlockAt(x, y, z))) continue;
            gone.add(k); ws.inert.remove(k); markDirty(ws, x, z);
        }
        if (!gone.isEmpty()) ws.engine.removedBatch(gone);
    }
    private void removedLater(Block b) { World w = b.getWorld(); long k = keyOf(b); later(() -> removedAt(w, List.of(k))); }

    void removedNow(Block b) { removedAt(b.getWorld(), List.of(keyOf(b))); }
    void recalc(Block b) { WorldState ws = state(b); if (ws != null) ws.engine.refresh(List.of(keyOf(b))); }

    // ---- facade helpers
    Optional<Boolean> isPlayerBlock(Block b) { WorldState ws = state(b); if (ws == null || !solidEnough(b)) return Optional.empty(); return Optional.of(ws.engine.isTracked(keyOf(b))); }
    boolean isGeneratedSolid(Block b) { WorldState ws = state(b); return ws != null && solidEnough(b) && !ws.engine.isTracked(keyOf(b)) && !ws.inert.contains(keyOf(b)); }
    boolean isGeneratedNonSupporting(Block b) { WorldState ws = state(b); return ws != null && solidEnough(b) && !ws.engine.isTracked(keyOf(b)) && ws.inert.contains(keyOf(b)); }
    int supportStrength(Block b) {
        WorldState ws = state(b); if (ws == null) return 0; long k = keyOf(b);
        if (ws.engine.isTracked(k)) return (int) Math.max(0, Math.floor(ws.engine.support(k)));
        return isGeneratedSolid(b) ? (int) ws.engine.cfg.budget : 0;
    }
    void markTerrain(Block b) {
        WorldState ws = state(b); if (ws == null || !solidEnough(b)) return; long k = keyOf(b);
        ws.inert.remove(k); markDirty(ws, b.getX(), b.getZ()); ws.engine.removed(b.getX(), b.getY(), b.getZ());   // untrack; block stays, now a source
    }
    void markInert(Block b) {
        WorldState ws = state(b); if (ws == null || !solidEnough(b)) return; long k = keyOf(b);
        ws.inert.add(k); markDirty(ws, b.getX(), b.getZ()); ws.engine.removed(b.getX(), b.getY(), b.getZ());
    }
    void clearGenerated(Block b) {
        WorldState ws = state(b); if (ws == null) return; long k = keyOf(b);
        ws.inert.remove(k); markDirty(ws, b.getX(), b.getZ());
        if (solidEnough(b)) trackPlaced(b); else ws.engine.removed(b.getX(), b.getY(), b.getZ());
    }

    // ---------------------------------------------------------------- falling
    private void fallBlock(WorldState ws, int x, int y, int z) {
        World w = ws.world; Block b = w.getBlockAt(x, y, z); long k = SupportEngine.key(x, y, z);
        markDirty(ws, x, z); ws.inert.remove(k);
        if (ws.noFall.contains(k)) {                                // just landed with no support: break instead of falling forever
            if (dropWhenUnsupportedLanding) b.breakNaturally(); else b.setType(Material.AIR, false);
            return;
        }
        PathGravityApi.beforeBlockFall(b);
        BlockState snapshot = b.getState(true);
        w.spawn(b.getLocation().toCenterLocation(), FallingBlock.class, fb -> {
            fb.setBlockState(snapshot);
            fb.setDamagePerBlock(0.2f); fb.setMaxDamage(10); fb.setHurtEntities(true); fb.setDropItem(true);
            fb.addScoreboardTag(FALL_TAG);
            clearContents(b);          // contents now live only in the falling block's snapshot; otherwise removal spills them AND they return on landing
            b.setType(Material.AIR, false);
        });
    }

    /** Empties the REAL block's storage (chest, barrel, furnace, shulker, hopper, lectern, jukebox, chiseled bookshelf, decorated pot, ...). Call only after the state was snapshotted. */
    private static void clearContents(Block b) {
        BlockState st = b.getState();
        try {
            if (st instanceof org.bukkit.block.Chest chest) chest.getBlockInventory().clear();     // one half only, never the whole double chest
            else if (st instanceof org.bukkit.inventory.BlockInventoryHolder h) h.getInventory().clear();
            else if (st instanceof org.bukkit.block.Container c) c.getInventory().clear();
        } catch (RuntimeException ignored) { }
    }

    private FallingBlockHook hookFor(FallingBlock fb) { for (FallingBlockHook h : PathGravityApi.HOOKS) if (h.owns(fb)) return h; return null; }

    /** A falling block lands (ours or vanilla's). */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent e) {
        Block block = e.getBlock(); WorldState ws = state(block); if (ws == null) return;
        if (e.getEntity() instanceof FallingBlock fb) {
            FallingBlockHook hook = hookFor(fb);
            if (hook != null && hook.onLanding(fb, e)) return;
            if (e.getTo() == fb.getBlockData().getMaterial()) {
                boolean underWater = block.getType() == Material.WATER && block.getBlockData() instanceof Levelled lv && lv.getLevel() == 0;
                PathGravityApi.breakWithCustomDrops(block);      // custom-drop blocks that the landing block crushes
                queueTrack(block, true, underWater ? () -> {
                    BlockData d = block.getBlockData();
                    if (d instanceof Waterlogged wl) wl.setWaterlogged(true);
                    if (d instanceof Lightable li) li.setLit(false);
                    block.setBlockData(d, true);
                } : null, hook == null ? null : () -> hook.afterGravityPlaced(fb, block));
            } else if (e.getTo().isAir()) removedLater(block);   // a sand-style block turned into a falling entity
            return;
        }
        if (e.getTo().isAir()) { if (solidEnough(block)) removedLater(block); }
        else if (solidEnough(e.getTo(), block)) trackLater(block);
    }

    @EventHandler public void onDropItemsAsFallingBlock(EntityDropItemEvent e) {
        if (!(e.getEntity() instanceof FallingBlock fb)) return;
        FallingBlockHook hook = hookFor(fb);
        if (hook != null && hook.onItemDrop(fb, e)) return;
        if (!GRAVITY_IGNORED.contains(fb.getBlockData().getMaterial())) e.setCancelled(true);
    }

    /** A falling block hit something it can't replace ("smush torches and stuff"). */
    @EventHandler(ignoreCancelled = true)
    public void onGravityBlockHitFloor(EntityRemoveEvent e) {
        if (e.getCause() != EntityRemoveEvent.Cause.DROP || !(e.getEntity() instanceof FallingBlock fb)) return;
        FallingBlockHook hook = hookFor(fb);
        if (hook != null && hook.onRemoved(fb, e)) return;
        if (GRAVITY_IGNORED.contains(fb.getBlockData().getMaterial())) return;
        Block block = fb.getLocation().getBlock();
        WorldState ws = state(block); if (ws == null) return;
        if (solidEnough(block) && !Tag.FENCE_GATES.isTagged(block.getType())) {
            // The cell is already taken (another falling block landed there first): stack on top of the column instead of breaking anything.
            Block target = block.getRelative(BlockFace.UP); int guard = 0;
            while (guard++ < 64 && target.getY() < block.getWorld().getMaxHeight() - 1 && (solidEnough(target) || ws.pendingTrack.containsKey(keyOf(target)))) target = target.getRelative(BlockFace.UP);
            if (solidEnough(target) || target.getY() >= block.getWorld().getMaxHeight()) { spillBlockItem(fb); return; }
            if (!target.getType().isAir() && !target.isReplaceable()) { if (!PathGravityApi.breakWithCustomDrops(target)) target.breakNaturally(); }   // only non-solid decoration (torches, ...) gets smushed
            fb.getBlockState().copy(target.getLocation()).update(true);
            fb.setDropItem(false);
            final Block placed = target;
            queueTrack(placed, false, null, hook == null ? null : () -> hook.afterGravityPlaced(fb, placed));
            return;
        }
        if (!block.isReplaceable() || block.getType() == Material.SNOW) {
            if (!PathGravityApi.breakWithCustomDrops(block)) block.breakNaturally();
            fb.getBlockState().copy(block.getLocation()).update(true);
            fb.setDropItem(false);
            queueTrack(block, false, null, hook == null ? null : () -> hook.afterGravityPlaced(fb, block));
            return;
        }
        spillContents(fb);   // could neither land nor replace anything: its drop was cancelled, so don't lose the contents
    }

    /** No room to stack: give the block back as an item (with its contents spilled). */
    private static void spillBlockItem(FallingBlock fb) {
        spillContents(fb);
        Location at = fb.getLocation(); at.getWorld().dropItemNaturally(at, new org.bukkit.inventory.ItemStack(fb.getBlockData().getMaterial()));
        fb.setDropItem(false);
    }

    /** Drops what a falling container carries (chest items etc.) at the entity's position. */
    private static void spillContents(FallingBlock fb) {
        BlockState st = fb.getBlockState();
        org.bukkit.inventory.Inventory inv = null;
        if (st instanceof org.bukkit.inventory.BlockInventoryHolder h) inv = h.getInventory();
        else if (st instanceof org.bukkit.block.Container c) inv = c.getSnapshotInventory();
        if (inv == null) return;
        Location at = fb.getLocation();
        for (org.bukkit.inventory.ItemStack it : inv.getContents()) if (it != null && !it.getType().isAir()) at.getWorld().dropItemNaturally(at, it);
        inv.clear();
    }

    // ---- pick up falling blocks (shift + right click), via hooks
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onFallingBlockPickup(PlayerInteractEntityEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || !e.getPlayer().isSneaking() || !(e.getRightClicked() instanceof FallingBlock fb)) return;
        FallingBlockHook hook = hookFor(fb); if (hook == null) return;
        e.setCancelled(true); hook.onPickup(e.getPlayer(), fb);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onFallingBlockPickupFallback(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || !e.getPlayer().isSneaking()
                || (e.getAction() != org.bukkit.event.block.Action.RIGHT_CLICK_AIR && e.getAction() != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK)) return;
        FallingBlock fb = findTargetedFallingBlock(e); FallingBlockHook hook = fb != null ? hookFor(fb) : null; if (hook == null) return;
        boolean emptyHand = e.getPlayer().getInventory().getItemInMainHand().getType().isAir();
        hook.onPickup(e.getPlayer(), fb);
        if (emptyHand) { e.setCancelled(true); e.setUseInteractedBlock(Event.Result.DENY); e.setUseItemInHand(Event.Result.DENY); }
    }

    private FallingBlock findTargetedFallingBlock(PlayerInteractEvent e) {
        Player p = e.getPlayer(); Location eye = p.getEyeLocation(); Vector dir = eye.getDirection().normalize(), start = eye.toVector();
        FallingBlock closest = null; double best = 2.5;
        Location ip = e.getInteractionPoint(); if (ip != null) best = Math.min(best, ip.toVector().distance(start) + 0.05);
        for (Entity en : p.getNearbyEntities(3, 3, 3)) {
            if (!(en instanceof FallingBlock fb) || hookFor(fb) == null) continue;
            RayTraceResult hit = fb.getBoundingBox().rayTrace(start, dir, best);
            if (hit == null || hit.getHitPosition() == null) continue;
            double d = hit.getHitPosition().distance(start); if (d <= best) { closest = fb; best = d; }
        }
        return closest;
    }

    // ---------------------------------------------------------------- placing / growing
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) { trackPlaced(e.getBlockPlaced()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockForm(BlockFormEvent e) { if (solidEnough(e.getNewState().getType(), e.getBlock())) { trackLater(e.getBlock()); } }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockSpread(BlockSpreadEvent e) { if (solidEnough(e.getNewState().getType(), e.getBlock())) { trackLater(e.getBlock()); } }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockGrow(BlockGrowEvent e) { if (solidEnough(e.getNewState().getType(), e.getBlock())) { trackLater(e.getBlock()); } }

    @EventHandler(ignoreCancelled = true)
    public void onDispense(BlockDispenseEvent e) {
        if (e.getItem().getType() != Material.POWDER_SNOW_BUCKET || !(e.getBlock().getBlockData() instanceof Directional d)) return;
        trackLater(e.getBlock().getRelative(d.getFacing()));
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSaplingGrowthAttempt(StructureGrowEvent e) {
        Material m = e.getLocation().getBlock().getType();
        boolean starter = m != Material.BAMBOO_SAPLING && (Tag.SAPLINGS.isTagged(m) || m == Material.MANGROVE_PROPAGULE);
        if (!starter) return;
        if (e.isFromBonemeal() && saplingCancelBonemeal) { e.setCancelled(true); return; }
        if (saplingMultiplier < 1.0 && ThreadLocalRandom.current().nextDouble() >= saplingMultiplier) e.setCancelled(true);
    }

    /** Grown trees are player blocks; blocks that were already solid terrain (the dirt under a tree) stay terrain. */
    @EventHandler(ignoreCancelled = true)
    public void onTreeGrow(StructureGrowEvent e) {
        List<Block> fresh = new ArrayList<>();
        for (BlockState st : e.getBlocks()) { Block b = st.getBlock(); if (!solidEnough(b) && solidEnough(st.getType(), b)) fresh.add(b); }
        fresh.forEach(this::trackLater);
    }

    // ---------------------------------------------------------------- removing
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) { if (solidEnough(e.getBlock())) removedLater(e.getBlock()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBurn(BlockBurnEvent e) { if (solidEnough(e.getBlock())) removedLater(e.getBlock()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onLeavesDecay(LeavesDecayEvent e) { removedLater(e.getBlock()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFade(BlockFadeEvent e) { if (solidEnough(e.getBlock())) removedLater(e.getBlock()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFromTo(BlockFromToEvent e) { if (e.getToBlock().getType().isAir() && solidEnough(e.getBlock())) removedLater(e.getBlock()); }
    @EventHandler(priority = EventPriority.MONITOR)
    public void onCake(PlayerInteractEvent e) { Block b = e.getClickedBlock(); if (b != null && b.getType() == Material.CAKE) removedLater(b); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) { explode(e.getLocation().getWorld(), e.blockList()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) { explode(e.getBlock().getWorld(), e.blockList()); }
    private void explode(World w, List<Block> blocks) {
        if (state(w) == null) return;
        List<Long> keys = new ArrayList<>(); for (Block b : blocks) if (solidEnough(b)) keys.add(keyOf(b));
        if (!keys.isEmpty()) later(() -> removedAt(w, keys));
    }

    // ---------------------------------------------------------------- silent removals (/fill, WorldEdit, other plugins, breakNaturally ...)
    /** Physics updates fire around any block change, including ones that fire no break event. If a tracked block is gone, tell the engine. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onBlockPhysics(BlockPhysicsEvent e) {
        Block src = e.getSourceBlock(); Material sm = src.getType();
        if (sm == Material.MOVING_PISTON || sm == Material.PISTON_HEAD) return;
        WorldState ws = worlds.get(src.getWorld().getUID()); if (ws == null) return;
        checkGone(ws, src); checkGone(ws, e.getBlock());
    }
    private void checkGone(WorldState ws, Block b) {
        long k = keyOf(b);
        if (!ws.engine.isTracked(k) || solidEnough(b)) return;
        ws.physicsPending.add(k);
        if (!ws.physicsScheduled) { ws.physicsScheduled = true; later(() -> {
            ws.physicsScheduled = false; List<Long> keys = new ArrayList<>(ws.physicsPending); ws.physicsPending.clear(); removedAt(ws.world, keys); }); }
    }
    /** Safety net: slowly verify that every tracked block still exists, for changes that produce no events at all. */
    private void sweep() {
        for (WorldState ws : worlds.values()) {
            if (ws.sweepAt >= ws.sweepList.size()) { ws.sweepList = new ArrayList<>(ws.engine.trackedKeys()); ws.sweepAt = 0; }
            int end = Math.min(ws.sweepList.size(), ws.sweepAt + 4000); List<Long> gone = new ArrayList<>();
            for (; ws.sweepAt < end; ws.sweepAt++) {
                long k = ws.sweepList.get(ws.sweepAt); int x = SupportEngine.kx(k), z = SupportEngine.kz(k);
                if (ws.engine.isTracked(k) && ws.world.isChunkLoaded(x >> 4, z >> 4) && !solidEnough(ws.world.getBlockAt(x, SupportEngine.ky(k), z))) gone.add(k);
            }
            if (!gone.isEmpty()) removedAt(ws.world, gone);
        }
    }

    // ---------------------------------------------------------------- pistons
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent e) { piston(e.getBlock(), e.getBlocks(), e.getDirection()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent e) { piston(e.getBlock(), e.getBlocks(), e.getDirection().getOppositeFace()); }

    private void piston(Block pistonBlock, List<Block> moved, BlockFace moveDir) {
        World w = pistonBlock.getWorld(); WorldState ws = state(w); if (ws == null) return;
        Map<Long, Long> moves = new LinkedHashMap<>(); List<Long> around = new ArrayList<>();
        for (Block b : moved) {
            long old = keyOf(b), nw = SupportEngine.key(b.getX() + moveDir.getModX(), b.getY() + moveDir.getModY(), b.getZ() + moveDir.getModZ());
            moves.put(old, nw);
        }
        for (BlockFace f : new BlockFace[]{BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST}) around.add(keyOf(pistonBlock.getRelative(f)));
        around.add(keyOf(pistonBlock));
        later(() -> {
            Map<Long, Long> ok = new LinkedHashMap<>(); List<Long> lost = new ArrayList<>();
            for (var en : moves.entrySet()) {
                long nw = en.getValue();
                if (solidEnough(w.getBlockAt(SupportEngine.kx(nw), SupportEngine.ky(nw), SupportEngine.kz(nw)))) ok.put(en.getKey(), nw); else lost.add(en.getKey());
            }
            if (!ok.isEmpty()) ws.engine.relocate(ok);
            if (!lost.isEmpty()) removedAt(w, lost);
            for (long k : moves.keySet()) markDirty(ws, SupportEngine.kx(k), SupportEngine.kz(k));
            for (long k : moves.values()) markDirty(ws, SupportEngine.kx(k), SupportEngine.kz(k));
            ws.engine.refresh(around);
        }, 2L);
    }

    // ---------------------------------------------------------------- persistence (chunk PDC)
    private void markDirty(WorldState ws, int x, int z) { ws.dirtyChunks.add(chunkId(x >> 4, z >> 4)); }
    private static long chunkId(int cx, int cz) { return ((long) cx << 32) ^ (cz & 0xFFFFFFFFL); }
    private static boolean inChunk(long k, Chunk c) { return (SupportEngine.kx(k) >> 4) == c.getX() && (SupportEngine.kz(k) >> 4) == c.getZ(); }

    private void loadChunk(Chunk c) {
        WorldState ws = state(c.getWorld()); if (ws == null) return;
        var pdc = c.getPersistentDataContainer();
        long[] inert = pdc.get(inertKey, PersistentDataType.LONG_ARRAY);
        if (inert != null) for (long k : inert) ws.inert.add(k);
        long[] arr = pdc.get(blocksKey, PersistentDataType.LONG_ARRAY);
        if (arr == null || arr.length == 0) return;
        List<Long> keys = new ArrayList<>(arr.length); for (long k : arr) keys.add(k);
        ws.engine.load(keys);
    }
    private void saveChunk(WorldState ws, Chunk c) {
        var pdc = c.getPersistentDataContainer();
        List<Long> mine = new ArrayList<>(); for (long k : ws.engine.trackedKeys()) if (inChunk(k, c)) mine.add(k);
        if (mine.isEmpty()) pdc.remove(blocksKey); else pdc.set(blocksKey, PersistentDataType.LONG_ARRAY, mine.stream().mapToLong(Long::longValue).toArray());
        List<Long> in = new ArrayList<>(); for (long k : ws.inert) if (inChunk(k, c)) in.add(k);
        if (in.isEmpty()) pdc.remove(inertKey); else pdc.set(inertKey, PersistentDataType.LONG_ARRAY, in.stream().mapToLong(Long::longValue).toArray());
    }
    private void flushDirty() {
        for (WorldState ws : worlds.values()) {
            for (long id : ws.dirtyChunks) { int cx = (int) (id >> 32), cz = (int) id; if (ws.world.isChunkLoaded(cx, cz)) saveChunk(ws, ws.world.getChunkAt(cx, cz)); }
            ws.dirtyChunks.clear();
        }
    }
    @EventHandler public void onChunkLoad(ChunkLoadEvent e) { loadChunk(e.getChunk()); }
    @EventHandler public void onChunkUnload(ChunkUnloadEvent e) {
        WorldState ws = worlds.get(e.getWorld().getUID()); if (ws == null) return; Chunk c = e.getChunk(); saveChunk(ws, c);
        List<Long> mine = new ArrayList<>(); for (long k : ws.engine.trackedKeys()) if (inChunk(k, c)) mine.add(k);
        ws.engine.unload(mine); ws.inert.removeIf(k -> inChunk(k, c)); ws.cracked.removeIf(k -> inChunk(k, c)); ws.dirtyChunks.remove(chunkId(c.getX(), c.getZ()));
    }
    @EventHandler public void onWorldUnload(WorldUnloadEvent e) { WorldState ws = worlds.remove(e.getWorld().getUID()); if (ws != null) for (Chunk c : e.getWorld().getLoadedChunks()) saveChunk(ws, c); }

    // ---------------------------------------------------------------- commands
    @Override public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        String sub = a.length == 0 ? "" : a[0].toLowerCase();
        switch (sub) {
            case "reload" -> {
                reloadConfig(); loadSettings();
                for (WorldState ws : worlds.values()) { SupportEngine.Config c = readConfig(), cur = ws.engine.cfg; cur.budget = c.budget; cur.side = c.side; cur.upRatio = c.upRatio; cur.hangRatio = c.hangRatio; cur.k = c.k; cur.clamp = c.clamp; cur.prop = c.prop; cur.bubble = c.bubble; cur.floor = c.floor; ws.engine.recomputeAll(); }
                s.sendMessage("PathGravity config reloaded; support recomputed (no blocks were dropped).");
            }
            case "stats" -> { int n = 0; for (WorldState ws : worlds.values()) n += ws.engine.trackedCount(); s.sendMessage("Tracked player blocks: " + n + " in " + worlds.size() + " world(s)."); }
            case "view" -> {
                if (!(s instanceof Player p)) { s.sendMessage("Players only."); return true; }
                if (viewers.remove(p.getUniqueId())) p.sendMessage("Support view off."); else { viewers.add(p.getUniqueId()); p.sendMessage("Support view on (action bar). Run again to turn off."); }
            }
            case "inspect" -> {
                if (!(s instanceof Player p)) { s.sendMessage("Players only."); return true; }
                Block b = p.getTargetBlockExact(20); if (b == null) { p.sendMessage("Look at a block."); return true; }
                WorldState ws = state(b); if (ws == null) { p.sendMessage("World not enabled."); return true; }
                p.sendMessage(describe(ws, b, true));
            }
            case "mark" -> {   // /pg mark terrain|inert|player
                if (!(s instanceof Player p) || a.length < 2) { s.sendMessage("/pg mark <terrain|inert|player> (looking at a block)"); return true; }
                Block b = p.getTargetBlockExact(20); if (b == null) { p.sendMessage("Look at a block."); return true; }
                switch (a[1].toLowerCase()) { case "terrain" -> markTerrain(b); case "inert" -> markInert(b); case "player" -> clearGenerated(b); default -> { p.sendMessage("terrain, inert or player"); return true; } }
                p.sendMessage("Marked " + a[1].toLowerCase() + ": " + describe(state(b), b, false));
            }
            default -> s.sendMessage("/pathgravity <inspect|view|mark|reload|stats>");
        }
        return true;
    }

    private String describe(WorldState ws, Block b, boolean path) {
        long k = keyOf(b);
        if (!ws.engine.isTracked(k)) {
            if (!solidEnough(b)) return b.getType() == Material.BUBBLE_COLUMN ? "Bubble column (offers " + (int) ws.engine.cfg.bubble + " upward)" : "Not a supporting block";
            return ws.inert.contains(k) ? "Generated, non-supporting (never falls, supports nothing)" : "Terrain (support " + (int) ws.engine.cfg.budget + ")";
        }
        StringBuilder sb = new StringBuilder(String.format("Player block, support %.1f", ws.engine.support(k)));
        if (path) {
            int hops = 0; long cur = k;
            while (hops < 200) { long par = ws.engine.parent(cur); if (par == Long.MIN_VALUE) { sb.append(hops == 0 ? "; self-supported (fixed rule)" : "; path ends at a source after " + hops + " hop(s)"); break; } hops++; if (!ws.engine.isTracked(par)) { sb.append("; path to a source: ").append(hops).append(" hop(s)"); break; } cur = par; }
        }
        return sb.toString();
    }
    private void tickViewers() {
        for (UUID id : viewers) {
            Player p = getServer().getPlayer(id); if (p == null) continue;
            Block b = p.getTargetBlockExact(20); if (b == null) continue; WorldState ws = state(b); if (ws == null) continue;
            p.sendActionBar(net.kyori.adventure.text.Component.text(describe(ws, b, false)));
        }
    }
}