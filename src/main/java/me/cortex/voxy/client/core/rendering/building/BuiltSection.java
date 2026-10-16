package me.cortex.voxy.client.core.rendering.building;

import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.commonImpl.VoxyCommon;

import java.util.Arrays;

//TODO: also have an AABB size stored
public final class BuiltSection {
    public static final boolean VERIFY_BUILT_SECTION_OFFSETS = VoxyCommon.isVerificationFlagOn("verifyBuiltSectionOffsets");
    private me.cortex.voxy.common.world.remote.CoverageStore coverage;
    private long generation;
    private long[] neighborGenerations;
    private int neighborMask;
    private me.cortex.voxy.client.core.model.ModelFactory appearanceFactory;
    private long appearanceGeneration;
    public record AppearanceStamp(me.cortex.voxy.client.core.model.ModelFactory factory, long generation) {
        public boolean isCurrent() { return this.factory.appearance().generation() == this.generation; }
    }
    public AppearanceStamp appearanceStamp() {
        return this.appearanceFactory == null ? null : new AppearanceStamp(this.appearanceFactory, this.appearanceGeneration);
    }
    public void stampAppearance(me.cortex.voxy.client.core.model.ModelFactory factory, long generation) {
        this.appearanceFactory = factory;
        this.appearanceGeneration = generation;
    }
    private java.util.function.LongConsumer buildCompletion;
    public void onBuildConsumed(java.util.function.LongConsumer completion) { this.buildCompletion = completion; }
    /** Release the per-position build slot after the node manager has accepted or rejected this result. */
    public void buildConsumed() {
        var completion = this.buildCompletion;
        this.buildCompletion = null;
        if (completion != null) completion.accept(this.position);
    }
    public void stamp(me.cortex.voxy.common.world.remote.CoverageStore coverage,long generation){this.coverage=coverage;this.generation=generation;}
    public me.cortex.voxy.common.world.remote.CoverageStore coverage(){return coverage;}
    public long generation(){return generation;}
    public long latestGeneration(){return coverage==null?generation:coverage.meshGeneration(position);}
    public void stampNeighbors(long[] generations) { this.stampNeighbors(generations, 63); }
    public void stampNeighbors(long[] generations, int mask) { this.neighborGenerations = generations; this.neighborMask = mask; }
    public boolean isCurrent() {
        if (this.appearanceFactory != null && this.appearanceFactory.appearance().generation() != this.appearanceGeneration) return false;
        if (coverage == null) return true;
        if (latestGeneration() != generation || (generation & 1) != 0) return false;
        if (neighborGenerations != null) {
            for (int face = 0; face < 6; face++) {
                if ((neighborMask & (1 << face)) == 0) continue;
                long expected = neighborGenerations[face];
                if ((expected & 1) != 0 || coverage.neighborMeshGeneration(position, face) != expected) return false;
            }
        }
        return true;
    }
    public final long position;
    public final byte childExistence;
    public final int aabb;
    public final MemoryBuffer geometryBuffer;
    public final int[] offsets;
    public final MemoryBuffer occupancy;

    private BuiltSection(long position, byte children) {
        this(position, children, -1, null, null, null);
    }

    public static BuiltSection empty(long position) {
        return new BuiltSection(position, (byte) 0);
    }
    public static BuiltSection emptyWithChildren(long position, byte children) {
        return new BuiltSection(position, children);
    }

    public BuiltSection(long position, byte childExistence, int aabb, MemoryBuffer geometryBuffer, int[] offsets, MemoryBuffer occupancy) {
        this.position = position;
        this.childExistence = childExistence;
        this.aabb = aabb;
        this.geometryBuffer = geometryBuffer;
        this.offsets = offsets;
        if (offsets != null && VERIFY_BUILT_SECTION_OFFSETS) {
            for (int i = 0; i < offsets.length-1; i++) {
                int delta = offsets[i+1] - offsets[i];
                if (delta<0||delta>=(1<<16)) {
                    throw new IllegalArgumentException("Offsets out of range");
                }
            }
        }
        this.occupancy = occupancy;
    }

    public BuiltSection clone() {
        var copy=new BuiltSection(this.position, this.childExistence, this.aabb, this.geometryBuffer!=null?this.geometryBuffer.copy():null, this.offsets!=null?Arrays.copyOf(this.offsets, this.offsets.length):null, this.occupancy!=null?this.occupancy.copy():null);
        copy.stamp(this.coverage,this.generation);
        // Captured generations are immutable, including when a mesh enters the geometry cache.
        copy.neighborGenerations = this.neighborGenerations;
        copy.neighborMask = this.neighborMask;
        copy.appearanceFactory = this.appearanceFactory;
        copy.appearanceGeneration = this.appearanceGeneration;
        return copy;
    }

    public void free() {
        if (this.geometryBuffer != null) {
            this.geometryBuffer.free();
        }
        if (this.occupancy != null) {
            this.occupancy.free();
        }
    }

    public boolean isEmpty() {
        return this.geometryBuffer == null;
    }
}
