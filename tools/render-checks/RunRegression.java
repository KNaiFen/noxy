import java.nio.file.Path;

/** Supplies launcher paths only; no game or user configuration is loaded. */
public final class RunRegression {
    public static void main(String[] args) throws Exception {
        net.minecraftforge.fml.loading.FMLPaths.loadAbsolutePaths(Path.of("game").toAbsolutePath());
        Class.forName(args[0]).getMethod("main", String[].class)
                .invoke(null, (Object) java.util.Arrays.copyOfRange(args, 1, args.length));
    }
}
