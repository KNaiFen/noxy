import java.util.Arrays;
import java.util.SplittableRandom;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper;
import me.cortex.voxy.common.world.other.Mipper;

/** Compares the uniform shortcut against the original four-level traversal. */
public final class SectionMipperBenchmark {
    private static final int CALLS = 500;

    private static void reference(VoxelizedSection section) {
        var data = section.section;
        for (int size = 16, input = 0, child = 1; size > 1; input += size * size * size, size /= 2, child *= 2) {
            int row = size, plane = size * size, output = input + plane * size;
            for (int y = 0; y < size; y += 2) for (int z = 0; z < size; z += 2) for (int x = 0; x < size; x += 2) {
                int i = input + y * plane + z * row + x;
                data[output++] = Mipper.mip(data[i], data[i + 1], data[i + row], data[i + row + 1],
                        data[i + plane], data[i + plane + 1], data[i + plane + row], data[i + plane + row + 1], null, child);
            }
        }
    }

    public static void main(String[] args) {
        var rng = new SplittableRandom(0x15A7E);
        var before = VoxelizedSection.createEmpty();
        var after = VoxelizedSection.createEmpty();
        for (int trial = 0; trial < 250; trial++) {
            // Uniform inputs exercise arbitrary face masks, light, biome and water summaries.
            Arrays.fill(before.section, 0, 4096, rng.nextLong());
            System.arraycopy(before.section, 0, after.section, 0, 4096);
            reference(before);
            WorldVoxilizedSectionMipper.mipSection(after, null);
            if (!Arrays.equals(before.section, after.section)) throw new AssertionError("uniform mip mismatch " + trial);
        }
        for (String scene : new String[] {"air", "solid", "varied-light"}) {
            for (int i = 0; i < 4096; i++) before.section[i] = switch (scene) {
                case "air" -> 1L << 7;
                case "solid" -> 1L << 27;
                default -> ((long) rng.nextInt(256) << 56) | (1L << 27);
            };
            System.arraycopy(before.section, 0, after.section, 0, 4096);
            long[] legacy = new long[7], current = new long[7];
            for (int round = -5; round < legacy.length; round++) {
                long start = System.nanoTime();
                for (int i = 0; i < CALLS; i++) reference(before);
                long middle = System.nanoTime();
                for (int i = 0; i < CALLS; i++) WorldVoxilizedSectionMipper.mipSection(after, null);
                long end = System.nanoTime();
                if (round >= 0) {
                    legacy[round] = middle - start;
                    current[round] = end - middle;
                }
                if (!Arrays.equals(before.section, after.section)) throw new AssertionError("mip mismatch " + scene);
            }
            Arrays.sort(legacy);
            Arrays.sort(current);
            System.out.printf(java.util.Locale.ROOT, "BENCH section_mip %s before_ns=%.1f after_ns=%.1f speedup=%.3fx hash=%08x%n",
                    scene, legacy[3] / (double) CALLS, current[3] / (double) CALLS,
                    (double) legacy[3] / current[3], Arrays.hashCode(after.section));
        }
    }
}
