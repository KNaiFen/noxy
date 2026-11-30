import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import org.rocksdb.*;

/** Loads the libraries extracted from an installation package and checks real native work. */
public class NativeLibraryCheck {
    public static void main(String[] args) throws Exception {
        byte[] data = new byte[32768];
        new Random(8193).nextBytes(data);
        RocksDB.loadLibrary();
        var path = Path.of(args[0], "database");
        try (var options = new Options().setCreateIfMissing(true).setCompressionType(CompressionType.LZ4_COMPRESSION)) {
            try (var db = RocksDB.open(options, path.toString())) { db.put(new byte[]{1}, data); }
            try (var db = RocksDB.open(options, path.toString())) {
                if (!Arrays.equals(data, db.get(new byte[]{1}))) throw new AssertionError("RocksDB reopen");
            }
        }
        if (args[1].startsWith("noxy")) {
            if (args[1].equals("noxy")) {
                var factoryClass = Class.forName("net.jpountz.lz4.LZ4Factory");
                var factory = factoryClass.getMethod("nativeInstance").invoke(null);
                var compressed = (byte[]) Class.forName("net.jpountz.lz4.LZ4Compressor").getMethod("compress", byte[].class)
                        .invoke(factoryClass.getMethod("fastCompressor").invoke(factory), (Object) data);
                var restored = (byte[]) Class.forName("net.jpountz.lz4.LZ4FastDecompressor").getMethod("decompress", byte[].class, int.class)
                        .invoke(factoryClass.getMethod("fastDecompressor").invoke(factory), compressed, data.length);
                if (!Arrays.equals(data, restored)) throw new AssertionError("LZ4 round trip");
            }
            var zstd = Class.forName("org.lwjgl.util.zstd.Zstd");
            var input = ByteBuffer.allocateDirect(data.length).put(data).flip();
            var output = ByteBuffer.allocateDirect(data.length * 2);
            long size = (long) zstd.getMethod("ZSTD_compress", ByteBuffer.class, ByteBuffer.class, int.class).invoke(null, output, input, 1);
            if ((boolean) zstd.getMethod("ZSTD_isError", long.class).invoke(null, size)) throw new AssertionError("Zstd compression");
            output.limit(Math.toIntExact(size));
            var decoded = ByteBuffer.allocateDirect(data.length);
            long length = (long) zstd.getMethod("ZSTD_decompress", ByteBuffer.class, ByteBuffer.class).invoke(null, decoded, output);
            if (length != data.length) throw new AssertionError("Zstd decompression");
            byte[] restored = new byte[data.length];
            decoded.get(restored);
            if (!Arrays.equals(data, restored)) throw new AssertionError("LWJGL Zstd round trip");
        } else {
            var zstd = Class.forName("com.github.luben.zstd.Zstd");
            var compressed = (byte[]) zstd.getMethod("compress", byte[].class).invoke(null, (Object) data);
            var restored = (byte[]) zstd.getMethod("decompress", byte[].class, int.class).invoke(null, compressed, data.length);
            if (!Arrays.equals(data, restored)) throw new AssertionError("Zstd JNI round trip");
        }
        System.out.println("NATIVE_LIBRARY_PASS " + args[1] + " " + System.getProperty("os.name") + " " + System.getProperty("os.arch"));
    }
}
