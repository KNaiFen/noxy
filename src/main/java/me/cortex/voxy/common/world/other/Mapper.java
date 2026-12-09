package me.cortex.voxy.common.world.other;

import me.cortex.voxy.common.config.NoxyRenderConfig;

import com.mojang.serialization.Dynamic;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.IMappingStorage;
import me.cortex.voxy.common.world.other.Mapper.BiomeEntry;
import me.cortex.voxy.common.world.other.Mapper.StateEntry;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.datafix.fixes.References;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

import org.lwjgl.system.MemoryUtil;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;


//There are independent mappings for biome and block states, these get combined in the shader and allow for more
// variaty of things
public class Mapper {
    private static final int BLOCK_STATE_TYPE = 1;
    private static final int BIOME_TYPE = 2;

    private final IMappingStorage storage;
    public static final long UNKNOWN_MAPPING = -1;
    public static final long AIR = 0;
    public static final int MAX_BIOME_COUNT = 512;

    private static final VarHandle STATE_ELEMENT = MethodHandles.arrayElementVarHandle(StateEntry[].class);
    private static final VarHandle BYTE_ELEMENT = MethodHandles.arrayElementVarHandle(byte[].class);
    private static final VarHandle BIOME_ELEMENT = MethodHandles.arrayElementVarHandle(BiomeEntry[].class);

    private final ReentrantLock blockLock = new ReentrantLock();
    private final ConcurrentHashMap<BlockState, StateEntry> block2stateEntry = new ConcurrentHashMap<>(2000,0.75f, 10);
    private final ObjectArrayList<StateEntry> blockId2stateEntry = new ObjectArrayList<>();
    private volatile StateEntry[] stateSnapshot;
    private volatile byte[] opacitySnapshot;
    private volatile int stateCount;


    private final ReentrantLock biomeLock = new ReentrantLock();
    private final ConcurrentHashMap<String, BiomeEntry> biome2biomeEntry = new ConcurrentHashMap<>(2000,0.75f, 10);
    private final ObjectArrayList<BiomeEntry> biomeId2biomeEntry = new ObjectArrayList<>();
    private volatile BiomeEntry[] biomeSnapshot;
    private volatile int biomeCount;
    private boolean warnedBiomeLimit;
    private final ReentrantLock biomeCallbackLock = new ReentrantLock();
    private int nextBiomeCallbackId;

    private volatile Consumer<StateEntry> newStateCallback;
    private Consumer<BiomeEntry> newBiomeCallback;
    public Mapper(IMappingStorage storage) {
        this.storage = storage;
        //Insert air since its a special entry (index 0)
        var airEntry = new StateEntry(0, Blocks.AIR.defaultBlockState());
        this.block2stateEntry.put(airEntry.state, airEntry);
        this.blockId2stateEntry.add(airEntry);

        this.loadFromStorage();
    }


    public static boolean isAir(long id) {
        //Note: air can mean void, cave or normal air, as the block state is remapped during ingesting
        return (id&(((1L<<20)-1)<<27)) == 0;
    }

    public static int getBlockId(long id) {
        return (int) ((id>>27)&((1<<20)-1));
    }

    public static int getBiomeId(long id) {
        return (int) ((id>>47)&0x1FF);
    }

    public static int getLightId(long id) {
        return (int) ((id>>56)&0xFF);
    }

    public static long withLight(long id, int light) {
        return (id&(~(0xFFL<<56)))|(Integer.toUnsignedLong(light&0xFF)<<56);
    }

    public static long withBlockBiome(long id, int block, int biome) {
        return (id & (0xFFL << 56)) | ((block & 0xFFFFFL) << 27) | ((biome & 0x1FFL) << 47);
    }

    public static long airWithLight(int light) {
        return Integer.toUnsignedLong(light&0xFF)<<56;
    }

    public void setStateCallback(Consumer<StateEntry> stateCallback) {
        this.newStateCallback = stateCallback;
    }

    public void setBiomeCallback(Consumer<BiomeEntry> biomeCallback) {
        this.biomeCallbackLock.lock();
        try {
            this.newBiomeCallback = biomeCallback;
            this.nextBiomeCallbackId = this.biomeCount;
        } finally {
            this.biomeCallbackLock.unlock();
        }
    }

    private void loadFromStorage() {
        //TODO: FIXME: have/store the minecraft version the mappings are from (the data version)
        // SharedConstants.getGameVersion().dataVersion().id()
        // then use this to create an update path instead

        var mappings = this.storage.getIdMappingsData();
        List<StateEntry> sentries = new ArrayList<>();
        List<BiomeEntry> bentries = new ArrayList<>();
        List<StateEntry> fixedStates = new ArrayList<>();

        boolean[] forceResave = new boolean[1];
        for (var entry : mappings.int2ObjectEntrySet()) {
            int entryType = entry.getIntKey()>>>30;
            int id = entry.getIntKey() & ((1<<30)-1);
            if (entryType == BLOCK_STATE_TYPE) {
                forceResave[0] = false;
                var sentry = StateEntry.deserialize(id, entry.getValue(), forceResave);
                if (id == 0) {
                    if (!sentry.state.isAir()) throw new IllegalStateException("Block entry 0 must be air");
                    continue;
                }
                if (sentry.state.isAir()) {
                    Logger.warn("Missing block state for id " + id + "; retaining its stored mapping");
                    sentries.add(new StateEntry(id, Blocks.AIR.defaultBlockState()));
                    continue;
                }
                sentries.add(sentry);
                if (forceResave[0]) fixedStates.add(sentry);
                var oldEntry = this.block2stateEntry.putIfAbsent(sentry.state, sentry);
                if (oldEntry != null) {
                    Logger.warn("Multiple mappings for blockstate, using old state, expect things to possibly go really badly. " + oldEntry.id + ":" + sentry.id + ":" + sentry.state );
                }
            } else if (entryType == BIOME_TYPE) {
                var bentry = BiomeEntry.deserialize(id, entry.getValue());
                bentries.add(bentry);
                if (this.biome2biomeEntry.put(bentry.biome, bentry) != null) {
                    throw new IllegalStateException("Multiple mappings for biome entry");
                }
            } else {
                throw new IllegalStateException("Unknown entryType");
            }
        }

        //Insert into the arrays
        sentries.stream().sorted(Comparator.comparing(a->a.id)).forEach(entry -> {
            if (this.blockId2stateEntry.size() != entry.id) {
                throw new IllegalStateException("Block entry not ordered");
            }
            this.blockId2stateEntry.add(entry);
        });

        bentries.stream().sorted(Comparator.comparing(a->a.id)).forEach(entry -> {
            if (this.biomeId2biomeEntry.size() != entry.id) {
                throw new IllegalStateException("Biome entry not ordered. got " + entry.biome + " with id " + entry.id + " expected id " + this.biomeId2biomeEntry.size());
            }
            this.biomeId2biomeEntry.add(entry);
        });

        var states = this.blockId2stateEntry.toArray(new StateEntry[Math.max(16, this.blockId2stateEntry.size())]);
        int count = this.blockId2stateEntry.size();
        var opacities = new byte[states.length];
        for (int i = 0; i < count; i++) {
            BYTE_ELEMENT.setRelease(opacities, i, (byte) states[i].opacity);
        }
        this.opacitySnapshot = opacities;
        this.stateSnapshot = states;
        this.stateCount = count;
        this.biomeSnapshot = this.biomeId2biomeEntry.toArray(new BiomeEntry[Math.max(MAX_BIOME_COUNT, this.biomeId2biomeEntry.size())]);
        this.biomeCount = this.biomeId2biomeEntry.size();
        this.nextBiomeCallbackId = this.biomeCount;

        for (var entry : fixedStates) {
            byte[] serialized = entry.serialize();
            ByteBuffer buffer = MemoryUtil.memAlloc(serialized.length);
            try {
                buffer.put(serialized).flip();
                this.storage.putIdMapping(entry.id | (BLOCK_STATE_TYPE<<30), buffer);
            } finally {
                MemoryUtil.memFree(buffer);
            }
        }
    }

    public final int getBlockStateCount() {
        return this.stateCount;
    }

    private StateEntry registerNewBlockState(BlockState state) {
        StateEntry entry;
        this.blockLock.lock();
        try {
            entry = this.block2stateEntry.get(state);
            if (entry != null) return entry;
            entry = new StateEntry(this.blockId2stateEntry.size(), state);
            byte[] serialized = entry.serialize();
            ByteBuffer buffer = MemoryUtil.memAlloc(serialized.length);
            try {
                buffer.put(serialized);
                buffer.rewind();
                this.storage.putIdMapping(entry.id | (BLOCK_STATE_TYPE<<30), buffer);
            } finally {
                MemoryUtil.memFree(buffer);
            }
            this.blockId2stateEntry.add(entry);
            var snapshot = this.stateSnapshot;
            var opacities = this.opacitySnapshot;
            if (entry.id == snapshot.length) {
                int newLength = snapshot.length * 2;
                snapshot = Arrays.copyOf(snapshot, newLength);
                if (opacities == null) {
                    opacities = new byte[newLength];
                    for (int i = 0; i < entry.id; i++) {
                        if (snapshot[i] != null) BYTE_ELEMENT.setRelease(opacities, i, (byte) snapshot[i].opacity);
                    }
                } else {
                    opacities = Arrays.copyOf(opacities, newLength);
                }
            } else if (opacities == null) {
                opacities = new byte[snapshot.length];
                for (int i = 0; i < entry.id; i++) {
                    if (snapshot[i] != null) BYTE_ELEMENT.setRelease(opacities, i, (byte) snapshot[i].opacity);
                }
            }
            BYTE_ELEMENT.setRelease(opacities, entry.id, (byte) entry.opacity);
            if (opacities != this.opacitySnapshot) this.opacitySnapshot = opacities;
            STATE_ELEMENT.setRelease(snapshot, entry.id, entry);
            if (snapshot != this.stateSnapshot) this.stateSnapshot = snapshot;
            this.stateCount = entry.id + 1;
            this.block2stateEntry.put(state, entry);
        } finally {
            this.blockLock.unlock();
        }

        var callback = this.newStateCallback;
        if (callback != null) callback.accept(entry);
        return entry;
    }

    private BiomeEntry registerNewBiome(String biome) {
        BiomeEntry entry;
        boolean warnLimit = false;
        this.biomeLock.lock();
        try {
            entry = this.biome2biomeEntry.get(biome);
            if (entry != null) return entry;
            if (this.biomeCount >= MAX_BIOME_COUNT) {
                if (!this.warnedBiomeLimit) {
                    this.warnedBiomeLimit = true;
                    warnLimit = true;
                }
                entry = this.biomeId2biomeEntry.get(0);
                this.biome2biomeEntry.put(biome, entry);
                return entry;
            }
            entry = new BiomeEntry(this.biomeId2biomeEntry.size(), biome);
            byte[] serialized = entry.serialize();
            ByteBuffer buffer = MemoryUtil.memAlloc(serialized.length);
            try {
                buffer.put(serialized);
                buffer.rewind();
                this.storage.putIdMapping(entry.id | (BIOME_TYPE<<30), buffer);
            } finally {
                MemoryUtil.memFree(buffer);
            }
            this.biomeId2biomeEntry.add(entry);
            BIOME_ELEMENT.setRelease(this.biomeSnapshot, entry.id, entry);
            this.biomeCount = entry.id + 1;
            this.biome2biomeEntry.put(biome, entry);
        } finally {
            this.biomeLock.unlock();
            if (warnLimit) Logger.warn("Biome ID capacity reached; using biome 0 for additional biomes");
        }

        this.biomeCallbackLock.lock();
        try {
            while (this.nextBiomeCallbackId < this.biomeCount) {
                var next = (BiomeEntry) BIOME_ELEMENT.getAcquire(this.biomeSnapshot, this.nextBiomeCallbackId++);
                if (this.newBiomeCallback != null) this.newBiomeCallback.accept(next);
            }
        } finally {
            this.biomeCallbackLock.unlock();
        }
        return entry;
    }


    //TODO:FIXME: IS VERY SLOW NEED TO MAKE IT LOCK FREE, or at minimum use a concurrent map
    public long getBaseId(byte light, BlockState state, Holder<Biome> biome) {
        if (state.isAir()) return Byte.toUnsignedLong(light) <<56;//Special case and fast return for air, dont care about the biome
        return composeMappingId(light, this.getIdForBlockState(state), this.getIdForBiome(biome));
    }

    public BlockState getBlockStateFromBlockId(int blockId) {
        return ((StateEntry) STATE_ELEMENT.getAcquire(this.stateSnapshot, blockId)).state;
    }

    public int getIdForBlockState(BlockState state) {
        if (state.isAir()) {
            return 0;
        }
        var mapping = this.block2stateEntry.get(state);
        if (mapping == null) {
            mapping = this.registerNewBlockState(state);
        }
        return mapping.id;
    }

    public int getBlockStateOpacity(long mappingId) {
        return this.getBlockStateOpacity(getBlockId(mappingId));
    }

    public int getBlockStateOpacity(int blockId) {
        var opacities = this.opacitySnapshot;
        if (opacities != null && Integer.compareUnsigned(blockId, opacities.length) < 0) {
            return ((byte) BYTE_ELEMENT.getAcquire(opacities, blockId)) & 0xFF;
        }
        return ((StateEntry) STATE_ELEMENT.getAcquire(this.stateSnapshot, blockId)).opacity;
    }

    // IDs remain stable for the lifetime of this mapper; never share across worlds.
    private final java.util.concurrent.ConcurrentHashMap<Holder<Biome>, Integer> biomeIds = new java.util.concurrent.ConcurrentHashMap<>();

    public int getIdForBiome(Holder<Biome> biome) {
        if (NoxyRenderConfig.CONFIG.cacheBiomeIds) {
            Integer cached = this.biomeIds.get(biome);
            if (cached != null) return cached;
        }
        String biomeId = biome.unwrapKey().get().location().toString();
        var entry = this.biome2biomeEntry.get(biomeId);
        if (entry == null) {
            entry = this.registerNewBiome(biomeId);
        }
        if (NoxyRenderConfig.CONFIG.cacheBiomeIds) this.biomeIds.put(biome, entry.id);
        return entry.id;
    }

    public static long composeMappingId(byte light, int blockId, int biomeId) {
        if (blockId == AIR) {//Dont care about biome for air
            return Byte.toUnsignedLong(light)<<56;
        }
        return withBlockBiome(airWithLight(light), blockId, biomeId);
    }

    //TODO: fixme: synchronize access to this.blockId2stateEntry
    public StateEntry[] getStateEntries() {
        this.blockLock.lock();
        var set = new ArrayList<>(this.blockId2stateEntry);
        StateEntry[] out = new StateEntry[set.size()];
        int i = 0;
        for (var entry : set) {
            if (entry.id != i++) {
                throw new IllegalStateException();
            }
            out[i-1] = entry;
        }
        this.blockLock.unlock();
        return out;
    }

    public BiomeEntry[] getBiomeEntries() {
        int count = this.biomeCount;
        return Arrays.copyOf(this.biomeSnapshot, count);
    }

    public void forceResaveStates() {
        var blocks = new ArrayList<>(this.block2stateEntry.values());
        var biomes = this.getBiomeEntries();


        for (var entry : blocks) {
            if (entry.state.isAir() && entry.id == 0) {
                continue;
            }
            if (this.blockId2stateEntry.indexOf(entry) != entry.id) {
                throw new IllegalStateException("State Id NOT THE SAME, very critically bad. arr:" + this.blockId2stateEntry.indexOf(entry) + " entry: " + entry.id);
            }
            byte[] serialized = entry.serialize();
            ByteBuffer buffer = MemoryUtil.memAlloc(serialized.length);
            buffer.put(serialized);
            buffer.rewind();
            this.storage.putIdMapping(entry.id | (BLOCK_STATE_TYPE<<30), buffer);
            MemoryUtil.memFree(buffer);
        }

        for (var entry : biomes) {
            byte[] serialized = entry.serialize();
            ByteBuffer buffer = MemoryUtil.memAlloc(serialized.length);
            buffer.put(serialized);
            buffer.rewind();
            this.storage.putIdMapping(entry.id | (BIOME_TYPE<<30), buffer);
            MemoryUtil.memFree(buffer);
        }

        this.storage.flush();
    }

    public void close() {

    }


    public static final class StateEntry {
        public final int id;
        public final BlockState state;
        public final int opacity;
        public StateEntry(int id, BlockState state) {
            this.id = id;
            this.state = state;
            //Override opacity of leaves to be solid
            if (state.getBlock() instanceof LeavesBlock) {
                this.opacity = 15;
            } else {
                this.opacity = state.getLightBlock(new BlockGetter() {

                    @Override
                    public int getHeight() {
                        return 0;
                    }

                    @Override
                    public int getMinBuildHeight() {
                        return 0;
                    }

                    @Override
                    public BlockEntity getBlockEntity(BlockPos arg0) {
                        return null;
                    }

                    @Override
                    public BlockState getBlockState(BlockPos blockPos) {
                        return state;
                    }

                    @Override
                    public FluidState getFluidState(BlockPos blockPos) {
                        return state.getFluidState();
                    }
                    
                }, BlockPos.ZERO);
            }
        }

        public byte[] serialize() {
            try {
                var serialized = new CompoundTag();
                serialized.putInt("id", this.id);
                serialized.put("block_state", BlockState.CODEC.encodeStart(NbtOps.INSTANCE, this.state).result().get());
                var out = new ByteArrayOutputStream();
                NbtIo.writeCompressed(serialized, out);
                return out.toByteArray();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        public static StateEntry deserialize(int id, byte[] data, boolean[] forceResave) {
            try {
                var compound = NbtIo.readCompressed(new ByteArrayInputStream(data), NbtAccounter.unlimitedHeap());
                if (compound.getInt("id") != id) {
                    throw new IllegalStateException("Encoded id != expected id");
                }
                var bsc = compound.getCompound("block_state");
                var state = BlockState.CODEC.parse(NbtOps.INSTANCE, bsc);
                if (state.isError()) {
                    Logger.info("Could not decode blockstate, attempting fixes, error: "+ state.error().get().message());
                    // V100 is the first DFU schema that registers BLOCK_STATE in either variant.
                    bsc = (CompoundTag) DataFixers.getDataFixer().update(References.BLOCK_STATE, new Dynamic<>(NbtOps.INSTANCE,bsc),100, SharedConstants.getCurrentVersion().getDataVersion().getVersion()).getValue();
                    state = BlockState.CODEC.parse(NbtOps.INSTANCE, bsc);
                    if (state.isError()) {
                        Logger.error("Could not decode blockstate setting to air. id:" + id + " error: " + state.error().get().message());
                        return new StateEntry(id, Blocks.AIR.defaultBlockState());
                    } else {
                        Logger.info("Fixed blockstate to: " + state.getOrThrow());
                        forceResave[0] |= true;
                        return new StateEntry(id, state.getOrThrow());
                    }
                } else {
                    return new StateEntry(id, state.getOrThrow());
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
    }

    public static final class BiomeEntry {
        public final int id;
        public final String biome;

        public BiomeEntry(int id, String biome) {
            this.id = id;
            this.biome = biome;
        }

        public byte[] serialize() {
            try {
                var serialized = new CompoundTag();
                serialized.putInt("id", this.id);
                serialized.putString("biome_id", this.biome);
                var out = new ByteArrayOutputStream();
                NbtIo.writeCompressed(serialized, out);
                return out.toByteArray();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        public static BiomeEntry deserialize(int id, byte[] data) {
            try {
                var compound = NbtIo.readCompressed(new ByteArrayInputStream(data), NbtAccounter.unlimitedHeap());
                if (compound.getInt("id") != id) {
                    throw new IllegalStateException("Encoded id != expected id");
                }
                String biome = compound.getString("biome_id");
                return new BiomeEntry(id, biome);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
    }
}
