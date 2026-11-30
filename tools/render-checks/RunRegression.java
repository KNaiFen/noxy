import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Supplies launcher paths only; no game or user configuration is loaded. */
public final class RunRegression {
    static boolean neoForge() {
        return Boolean.getBoolean("noxy.check.neoforge");
    }

    static void setGameDirectory(Path path) throws Exception {
        String loader = neoForge() ? "net.neoforged" : "net.minecraftforge";
        Class.forName(loader + ".fml.loading.FMLPaths")
                .getMethod("loadAbsolutePaths", Path.class).invoke(null, path);
        if (neoForge()) {
            Class.forName("net.neoforged.fml.loading.LoadingModList")
                    .getMethod("of", List.class, List.class, List.class, List.class, Map.class)
                    .invoke(null, List.of(), List.of(), List.of(), List.of(), Map.of());
            Class.forName("net.neoforged.fml.ModList").getMethod("of", List.class, List.class)
                    .invoke(null, List.of(), List.of());
        }
    }

    static Path projectPath(String path) {
        return Path.of(System.getProperty("noxy.check.project", "../..")).resolve(path);
    }

    static String photonShadowReceiver(Path receiver) throws java.io.IOException {
        Path misc = receiver.getParent().getParent().getParent().resolve("misc");
        String source = java.nio.file.Files.readString(receiver);
        for (String include : List.of("noxy_compat.glsl", "noxy_curvature.glsl")) {
            String directive = "#include \"/include/misc/" + include + "\"";
            if (source.contains(directive)) source = source.replace(directive, java.nio.file.Files.readString(misc.resolve(include)));
        }
        return source;
    }

    static void initForgeModLoader(sun.misc.Unsafe unsafe) throws Exception {
        Class<?> loader = Class.forName("net.minecraftforge.fml.ModLoader");
        var instance = loader.getDeclaredField("INSTANCE");
        unsafe.putObject(unsafe.staticFieldBase(instance), unsafe.staticFieldOffset(instance), unsafe.allocateInstance(loader));
    }

    public static void main(String[] args) throws Exception {
        setGameDirectory(Path.of("game").toAbsolutePath());
        Class.forName(args[0]).getMethod("main", String[].class)
                .invoke(null, (Object) java.util.Arrays.copyOfRange(args, 1, args.length));
    }
}
