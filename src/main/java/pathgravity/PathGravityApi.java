package pathgravity;

import org.bukkit.block.Block;

import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.List;

public final class PathGravityApi {
    private PathGravityApi() {}

    static final List<FallingBlockHook> HOOKS = new CopyOnWriteArrayList<>();
    static final List<BlockCrushOverride> CRUSH = new CopyOnWriteArrayList<>();
    static final List<GravityRule> RULES = new CopyOnWriteArrayList<>();

    public static void registerFallingBlockHook(FallingBlockHook hook) { HOOKS.add(hook); }
    public static void registerCrushOverride(BlockCrushOverride o) { CRUSH.add(o); }
    public static void registerRule(GravityRule rule) { RULES.add(rule); }

    public static void beforeBlockFall(Block source) { for (FallingBlockHook h : HOOKS) h.beforeFall(source); }
    public static boolean breakWithCustomDrops(Block block) { for (BlockCrushOverride o : CRUSH) if (o.breakWithCustomDrops(block)) return true; return false; }

    private static PathGravityPlugin p() { return PathGravityPlugin.get(); }

    public static boolean isBlockSolidEnough(Block b) { return p().solidEnough(b); }
    /** Empty if the block isn't solid enough. */
    public static Optional<Boolean> isPlayerBlock(Block b) { return p().isPlayerBlock(b); }
    public static boolean isGeneratedSolid(Block b) { return p().isGeneratedSolid(b); }
    public static boolean isGeneratedNonSupportingSolid(Block b) { return p().isGeneratedNonSupporting(b); }
    /** Terrain = 1000, player block = current support rounded down, anything else is 0. */
    public static int supportStrength(Block b) { return p().supportStrength(b); }

    /** Treat this block as natural terrain (support 1000, never recalculated). */
    public static void markGeneratedBlock(Block b) { p().markTerrain(b); }
    public static void markAsGenerated(Block b) { p().markTerrain(b); }
    /** Treat this block so it never falls and also supports nothing around / above it */
    public static void markGeneratedNonSupportingBlock(Block b) { p().markInert(b); }
    public static void clearGeneratedBlock(Block b) { p().clearGenerated(b); }
    public static void invalidateGeneratedBlock(Block b) { p().clearGenerated(b); }
    /** Track a block the same way a player placing it would. */
    public static void placeBlock(Block b) { p().trackPlaced(b); }
    /** Recalculate this block and stuff around it. */
    public static void toBeRecalculated(Block b) { p().recalc(b); }
    public static void onRemoved(Block b) { p().removedNow(b); }
}
