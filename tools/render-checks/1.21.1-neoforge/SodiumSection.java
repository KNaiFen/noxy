import me.cortex.voxy.client.core.rendering.ISectionBounds;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;

final class SodiumSection extends RenderSection implements ISectionBounds {
    boolean opaque = true;
    SodiumSection() { super(null, 1, 0, 2); }
    public boolean voxy$isFullyOpaque() { return opaque; }
    public void voxy$setFullyOpaque(boolean value) { opaque = value; }
}
