import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/** Isolated synthetic lifecycle experiment; no Minecraft hooks, rendering, or production defaults. */
public final class BeaconLifecyclePrototype {
    record Session(long id, String name) {}
    record Key(String dimension, int x, int y, int z) {}
    record RawSegment(int height, float[] color) {}
    record Segment(int height, float r, float g, float b) {}
    record Bounds(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        boolean contains(double x, double y, double z) {
            return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
        }
    }
    enum Owner { NONE, VANILLA, LOD }
    static final class Entry {
        final Key key;
        List<Segment> segments = List.of();
        long token, version, observed, readyVersion = -1, readyGeneration = -1;
        boolean loaded, awaiting, vanillaDrawable;
        Entry(Key key) { this.key = key; }
    }

    static final class Cache {
        final int recordLimit, segmentLimit;
        final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>();
        Session session;
        long sequence, observation, generation;

        Cache(int recordLimit, int segmentLimit) {
            this.recordLimit = recordLimit;
            this.segmentLimit = segmentLimit;
        }

        void begin(Session next) {
            session = next;
            entries.clear();
            generation++;
        }

        // Zero explicitly reports a stale session or full loaded set. No hidden overflow record.
        long load(Session source, Key key) {
            if (!source.equals(session)) return 0;
            Entry entry = entries.get(key);
            if (entry == null) {
                if (entries.size() == recordLimit) {
                    Entry victim = null;
                    for (Entry candidate : entries.values())
                        if (!candidate.loaded && (victim == null || candidate.observed < victim.observed)) victim = candidate;
                    if (victim == null) return 0;
                    entries.remove(victim.key);
                }
                entry = new Entry(key);
                entries.put(key, entry);
            }
            entry.token = ++sequence;
            entry.loaded = entry.awaiting = true;
            entry.vanillaDrawable = false;
            return entry.token;
        }

        boolean publish(Session source, Key key, long token, List<RawSegment> input) {
            Entry entry = current(source, key, token);
            if (entry == null) return false;
            // Validate the whole external snapshot before changing any retained state.
            if (input.size() > segmentLimit) throw new IllegalArgumentException("segment-limit");
            var copied = new ArrayList<Segment>(input.size());
            for (RawSegment raw : input) {
                if (raw.height <= 0 || raw.color.length != 3) throw new IllegalArgumentException("segment-shape");
                for (float component : raw.color)
                    if (!Float.isFinite(component) || component < 0 || component > 1) throw new IllegalArgumentException("segment-color");
                copied.add(new Segment(raw.height, raw.color[0], raw.color[1], raw.color[2]));
            }
            if (!entry.segments.equals(copied)) {
                entry.segments = List.copyOf(copied);
                entry.version++;
                entry.readyVersion = -1;
            }
            entry.awaiting = false;
            entry.observed = ++observation;
            return true;
        }

        boolean unload(Session source, Key key, long token) {
            Entry entry = current(source, key, token);
            if (entry == null) return false;
            entry.loaded = entry.awaiting = entry.vanillaDrawable = false;
            return true;
        }

        boolean remove(Session source, Key key, long token) {
            if (!publish(source, key, token, List.of())) return false;
            return unload(source, key, token);
        }

        Entry current(Session source, Key key, long token) {
            Entry entry = entries.get(key);
            return source.equals(session) && entry != null && entry.loaded && entry.token == token ? entry : null;
        }

        void drawable(Session source, Key key, long token, boolean value) {
            Entry entry = current(source, key, token);
            if (entry != null) entry.vanillaDrawable = value;
        }

        void reloadResources() {
            generation++;
            for (Entry entry : entries.values()) entry.readyGeneration = -1;
        }

        boolean ready(Session source, Key key, long token, long version, long resourceGeneration) {
            Entry entry = entries.get(key);
            if (!source.equals(session) || entry == null || entry.token != token || entry.awaiting || entry.segments.isEmpty()
                    || entry.version != version || generation != resourceGeneration) return false;
            entry.readyVersion = version;
            entry.readyGeneration = resourceGeneration;
            return true;
        }

        Owner owner(Key key) {
            Entry entry = entries.get(key);
            if (entry == null || entry.awaiting || entry.segments.isEmpty()) return Owner.NONE;
            if (entry.loaded && entry.vanillaDrawable) return Owner.VANILLA;
            return entry.readyVersion == entry.version && entry.readyGeneration == generation ? Owner.LOD : Owner.NONE;
        }

        Bounds bounds(Key key) {
            Entry entry = entries.get(key);
            if (entry == null || entry.segments.isEmpty()) throw new IllegalStateException("no-beam");
            long precedingHeight = 0;
            for (int i = 0; i < entry.segments.size() - 1; i++) precedingHeight += entry.segments.get(i).height;
            // Last segment is always a visual 1024 blocks, regardless of its scanned height.
            return new Bounds(key.x + .3, key.y, key.z + .3, key.x + .7, key.y + precedingHeight + 1024, key.z + .7);
        }
    }

    static RawSegment segment(int height, float r, float g, float b) {
        return new RawSegment(height, new float[]{r, g, b});
    }
    static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        Session first = new Session(1, "same-server");
        Session second = new Session(2, "same-server");
        Key key = new Key("overworld", -20, 64, 30);
        Cache cache = new Cache(3, 3);
        cache.begin(first);
        long token = cache.load(first, key);
        float[] mutable = {1, 0, 0};
        var initial = List.of(new RawSegment(4, mutable), segment(7, .5f, .5f, 0));
        require(cache.publish(first, key, token, initial), "initial publication rejected");
        Entry entry = cache.entries.get(key);
        mutable[0] = 0;
        require(entry.segments.get(0).r == 1, "snapshot aliases mutable source color");
        long version = entry.version;
        cache.publish(first, key, token, List.of(segment(4, 1, 0, 0), segment(7, .5f, .5f, 0)));
        require(entry.version == version && entry.observed == 2, "identical publication rebuilt content");
        cache.ready(first, key, token, version, cache.generation);
        require(cache.owner(key) == Owner.LOD, "ready beam has no distant owner");
        cache.drawable(first, key, token, true);
        require(cache.owner(key) == Owner.VANILLA, "near owner did not suppress LOD");
        cache.drawable(first, key, token, false);
        require(cache.owner(key) == Owner.LOD, "near-to-far handoff lost ready beam");

        var changed = List.of(segment(4, 0, 0, 1), segment(2, .5f, 0, .5f));
        cache.publish(first, key, token, changed);
        require(entry.version == version + 1 && cache.owner(key) == Owner.NONE, "changed content used stale upload");
        require(!cache.ready(first, key, token, version, cache.generation), "old content completed after recolor");
        cache.ready(first, key, token, entry.version, cache.generation);
        Bounds bounds = cache.bounds(key);
        require(bounds.minY == 64 && bounds.maxY == 1092, "last scanned height replaced visual height");
        require(bounds.contains(-19.5, 68, 30.5) && bounds.contains(-19.3, 1092, 30.7), "whole beam is outside bounds");
        require(!bounds.contains(-19.5, 1093, 30.5), "bounds grew beyond visual top");
        require(entry.segments.get(1).r == .5f && entry.segments.get(1).b == .5f, "colored section changed order");
        cache.unload(first, key, token);
        require(cache.owner(key) == Owner.LOD && entry.segments.size() == 2, "unload deleted seen beam");
        require(!cache.publish(first, key, token, List.of()), "unloaded observer overwrote seen beam");
        long reloaded = cache.load(first, key);
        require(cache.owner(key) == Owner.NONE, "new BE inherited old drawable before first publication");
        require(!cache.publish(first, key, token, List.of()), "old BE token survived reload");
        cache.publish(first, key, reloaded, changed);
        require(cache.owner(key) == Owner.LOD, "same content could not reuse valid geometry");
        cache.publish(first, key, reloaded, List.of());
        require(cache.owner(key) == Owner.NONE && entry.segments.isEmpty(), "inactive getter retained old beam");
        cache.unload(first, key, reloaded);
        require(cache.owner(key) == Owner.NONE, "inactive unload resurrected beam");
        reloaded = cache.load(first, key);
        cache.publish(first, key, reloaded, changed);
        long oldGeneration = cache.generation;
        cache.ready(first, key, reloaded, entry.version, oldGeneration);
        cache.reloadResources();
        require(cache.owner(key) == Owner.NONE && entry.segments.size() == 2, "resource reload lost source or kept old GPU");
        require(!cache.ready(first, key, reloaded, entry.version, oldGeneration), "old resource upload published");
        cache.ready(first, key, reloaded, entry.version, cache.generation);
        require(cache.owner(key) == Owner.LOD, "resource reload did not restore same source");
        cache.remove(first, key, reloaded);
        require(cache.owner(key) == Owner.NONE && !entry.loaded, "confirmed removal behaved as unload");
        System.out.println("lifecycle passed: copied colors, dedup, recolor, inactive/unload/remove, BE/resource reload, owner handoff, visual top=1092");

        long staleVersion = entry.version;
        cache.begin(second);
        require(cache.entries.isEmpty() && cache.load(first, key) == 0, "same name aliased different world session");
        long nextToken = cache.load(second, key);
        require(!cache.publish(first, key, reloaded, changed) && !cache.ready(first, key, reloaded, staleVersion, cache.generation), "old session resurrected");
        cache.publish(second, key, nextToken, changed);
        Key otherDimension = new Key("the_nether", -20, 64, 30);
        long dimensionToken = cache.load(second, otherDimension);
        cache.publish(second, otherDimension, dimensionToken, List.of(segment(1, 0, 1, 0)));
        require(cache.entries.size() == 2 && cache.entries.get(key).segments.size() == 2, "dimension positions aliased");

        Entry valid = cache.entries.get(key);
        long validVersion = valid.version;
        List<Segment> retained = valid.segments;
        int rejected = 0;
        var invalid = List.of(
                List.of(segment(1, 1, 1, 1), segment(1, 1, 1, 1), segment(1, 1, 1, 1), segment(1, 1, 1, 1)),
                List.of(segment(0, 1, 1, 1)), List.of(segment(1, Float.NaN, 0, 0)),
                List.of(segment(1, 1.1f, 0, 0)), List.of(new RawSegment(1, new float[]{1, 0})));
        for (var snapshot : invalid) {
            try { cache.publish(second, key, nextToken, snapshot); }
            catch (IllegalArgumentException expected) { rejected++; }
            require(valid.version == validVersion && valid.segments == retained, "rejected input mutated source");
        }
        require(rejected == invalid.size(), "malformed snapshot silently accepted");
        Key third = new Key("overworld", 0, 64, 0), fourth = new Key("overworld", 10, 64, 0);
        long thirdToken = cache.load(second, third);
        cache.publish(second, third, thirdToken, List.of(segment(1, 1, 1, 1), segment(1, 1, 1, 1), segment(1, 1, 1, 1)));
        require(cache.entries.get(third).segments.size() == 3, "exact segment limit was rejected");
        require(cache.load(second, fourth) == 0 && cache.entries.size() == 3, "full loaded cache overflowed or evicted live source");
        cache.unload(second, otherDimension, dimensionToken);
        cache.unload(second, key, nextToken);
        // key was observed before otherDimension; rejection must not refresh it.
        require(cache.load(second, fourth) != 0 && !cache.entries.containsKey(key)
                && cache.entries.containsKey(otherDimension) && cache.entries.containsKey(third), "wrong seen victim or loaded eviction");
        require(cache.entries.size() == 3, "record count exceeded bound");
        long restoredToken = cache.load(second, key);
        cache.publish(second, key, restoredToken, changed);
        require(!cache.ready(second, key, nextToken, validVersion, cache.generation), "evicted incarnation upload rebound to same coordinate/version");
        require(cache.ready(second, key, restoredToken, cache.entries.get(key).version, cache.generation), "current incarnation upload rejected");
        System.out.println("boundary passed: sessions/dimensions isolated, rejected snapshots=5, loaded capacity rejection=1, seen evictions=2, stale-incarnation upload rejected, records=3");
        System.out.println("PASS synthetic lifecycle only; Minecraft hooks, shader material, visual handoff and performance are unverified");
    }
}
