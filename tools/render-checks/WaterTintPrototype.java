import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Common L4 colour field experiment only. Deliberately does not reconstruct fine biomes. */
public final class WaterTintPrototype {
    static final int STEP = 16;
    record Cell(int x, int y, int z) {}
    record Sample(int biome, boolean nonAir) {}
    record Result(Integer rgb, Set<Cell> dependencies) {}

    static Result tint(int x, int waterTop, int z, Map<Cell, Sample> samples, Map<Integer, Integer> colours) {
        int gx = Math.floorDiv(x, STEP), gz = Math.floorDiv(z, STEP);
        int y = Math.floorDiv(waterTop - 1, STEP);
        double fx = Math.floorMod(x, STEP) / (double) STEP;
        double fz = Math.floorMod(z, STEP) / (double) STEP;
        double[][] corners = new double[4][3];
        Set<Cell> dependencies = new HashSet<>();
        boolean complete = true;
        for (int cz = 0; cz < 2; cz++) for (int cx = 0; cx < 2; cx++) {
            int corner = cz * 2 + cx;
            for (int dz = -1; dz <= 0; dz++) for (int dx = -1; dx <= 0; dx++) {
                Cell key = new Cell(gx + cx + dx, y, gz + cz + dz);
                dependencies.add(key); // Includes absent and AIR cells: their later arrival invalidates the result.
                Sample sample = samples.get(key);
                if (sample == null || !sample.nonAir) { complete = false; continue; }
                Integer rgb = colours.get(sample.biome);
                if (rgb == null) { complete = false; continue; }
                for (int channel = 0; channel < 3; channel++)
                    corners[corner][channel] += ((rgb >>> (channel * 8)) & 255) / 4.0;
            }
        }
        if (!complete) return new Result(null, Set.copyOf(dependencies));
        int rgb = 0;
        for (int channel = 0; channel < 3; channel++) {
            double a = corners[0][channel] * (1 - fx) + corners[1][channel] * fx;
            double b = corners[2][channel] * (1 - fx) + corners[3][channel] * fx;
            rgb |= (int) Math.round(a * (1 - fz) + b * fz) << (channel * 8);
        }
        return new Result(rgb, Set.copyOf(dependencies));
    }

    // Fixed 16-byte little-endian block: four RGBA8 corners, alpha is override validity, never texture alpha.
    static byte[] encode(Result... corners) {
        if (corners.length != 4) throw new IllegalArgumentException("four corners required");
        byte[] bytes = new byte[16];
        for (Result corner : corners) if (corner.rgb == null) return bytes;
        for (int i = 0; i < 4; i++) {
            Integer colour = corners[i].rgb;
            bytes[i * 4] = (byte) (colour >>> 16);
            bytes[i * 4 + 1] = (byte) (colour >>> 8);
            bytes[i * 4 + 2] = colour.byteValue();
            bytes[i * 4 + 3] = (byte) 255;
        }
        return bytes;
    }

    public static void main(String[] args) {
        Map<Integer, Integer> palette = Map.of(1, 0, 2, 0xFFFFFF, 3, 0x336699);
        Map<Cell, Sample> samples = new HashMap<>();
        for (int z = -3; z <= 2; z++) for (int x = -3; x <= 2; x++)
            samples.put(new Cell(x, 3, z), new Sample(x < 0 ? 1 : 2, true));
        check(tint(0, 64, 0, samples, palette).rgb == 0x808080, "shared four-way corner averages real samples");
        check(tint(-16, 64, 0, samples, palette).rgb == 0, "negative coordinate floor division");
        check(tint(-1, 64, 0, samples, palette).rgb == 0x787878, "negative interior uses enclosing cell");
        check(tint(16, 64, 0, samples, palette).rgb == 0xFFFFFF, "opposite side");

        var expected = tint(0, 64, 0, samples, palette);
        var required = expected.dependencies.stream().sorted(java.util.Comparator.comparing(Cell::x).thenComparing(Cell::z)).toList();
        for (boolean reverse : List.of(false, true)) {
            Map<Cell, Sample> arriving = new HashMap<>();
            for (int i = 0; i < required.size(); i++) {
                Cell cell = required.get(reverse ? required.size() - 1 - i : i);
                arriving.put(cell, samples.get(cell));
                var result = tint(0, 64, 0, arriving, palette);
                check(result.dependencies.equals(expected.dependencies), "missing samples remain dependencies");
                check(i == required.size() - 1 ? result.rgb.equals(expected.rgb) : result.rgb == null,
                        "arrival order cannot publish an incomplete kernel");
            }
        }
        Cell missing = required.getFirst();
        Sample previous = samples.put(missing, new Sample(0, false));
        var pending = tint(0, 64, 0, samples, palette);
        check(pending.rgb == null, "AIR has no usable biome even if record is present");
        check(java.util.Arrays.equals(encode(expected, expected, pending, expected), new byte[16]),
                "missing one corner disables entire quad override");
        samples.put(missing, previous);
        byte[] encoded = encode(expected, expected, expected, expected);
        check(encoded.length == 16 && Byte.toUnsignedInt(encoded[0]) == 128 && encoded[3] == (byte)255,
                "RGBA8 validity layout");

        // All LODs evaluate the same field. Split edges at every STEP crossing before interpolation.
        double worstEdgeError = 0;
        for (int level = 0; level <= 4; level++) {
            int stride = 1 << level;
            for (int x = -16; x < 16; x += stride) {
                int left = tint(x, 64, 0, samples, palette).rgb & 255;
                int right = tint(x + stride, 64, 0, samples, palette).rgb & 255;
                for (int dx = 0; dx <= stride; dx++) {
                    double rendered = left + (right - left) * dx / (double)stride;
                    int atVertex = tint(x + dx, 64, 0, samples, palette).rgb & 255;
                    worstEdgeError = Math.max(worstEdgeError, Math.abs(rendered - atVertex));
                }
            }
        }
        check(worstEdgeError <= 1, "coarse/fine shared axis edge differs by at most one code after quantization");
        // A bilinear field is not the same as its two-triangle interpolation: retain this counterexample.
        double bilinearCenter = (0 + 255 + 255 + 0) / 4.0;
        double triangleCenter = 0;
        check(Math.abs(bilinearCenter - triangleCenter) == 127.5,
                "equal corner evaluation alone cannot prove matching triangle interiors");
        System.out.println("PASS negative coordinates, shared corners, reverse arrival, missing/AIR pending, RGBA8 layout");
        System.out.println("PASS L0..L4 common axis edges: maximum quantization difference=" + worstEdgeError);
        System.out.println("LIMIT common L4 field spans a 32-block kernel; triangle interior counterexample=127.5 colour codes");
        System.out.println("UNVERIFIED real biome capture, generation-atomic multi-section publication, visual quality, CPU/GPU cost");
    }

    static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
