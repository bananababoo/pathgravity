package pathgravity;

import org.bukkit.block.Block;

public interface BlockCrushOverride {
    /** Return true if you broke the block yourself. */
    boolean breakWithCustomDrops(Block block);
}
