package pathgravity;

import org.bukkit.block.Block;
import org.bukkit.entity.FallingBlock;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDropItemEvent;
import org.bukkit.event.entity.EntityRemoveEvent;

/** Register with {@link PathGravityApi#registerFallingBlockHook}. */
public interface FallingBlockHook {
    void beforeFall(Block source);
    boolean owns(FallingBlock fallingBlock);
    void onPickup(Player player, FallingBlock fallingBlock);
    /** Return true to skip */
    boolean onLanding(FallingBlock fallingBlock, EntityChangeBlockEvent event);
    void afterGravityPlaced(FallingBlock fallingBlock, Block placed);
    /** Return true to skip */
    boolean onItemDrop(FallingBlock fallingBlock, EntityDropItemEvent event);
    /** Return true to skip */
    boolean onRemoved(FallingBlock fallingBlock, EntityRemoveEvent event);
}
