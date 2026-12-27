package pathgravity;

import org.bukkit.block.Block;

/**
 * Register with {@link PathGravityApi#registerRule}.
 */
public interface GravityRule {
    /** True if this block should count as solid enough to hold weight (custom block states). */
    default boolean solid(Block block) { return false; }
    /**
     * A guaranteed support value for a player block, or Double.NaN for "no opinion".
     * Example: heated cooking pot -> 1000 (acts as an anchor), active conduit -> 1.
     * After the answer changes (a heat source appears or goes away) call {@link PathGravityApi#toBeRecalculated}.
     */
    default double fixedSupport(Block block) { return Double.NaN; }
}
