import java.io.*;
import java.lang.invoke.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.rendering.building.RenderDataFactory;
import sun.misc.Unsafe;

/** Real captured sections, isolated preparation timing; never a whole-frame benchmark. */
public class MeshPrepareBenchmark {
    static Field field(Class<?> c,String n)throws Exception{var f=c.getDeclaredField(n);f.setAccessible(true);return f;}
    public static void main(String[] args)throws Throwable {
        long[][] inputs;int[] ids;long[] metadata;
        try(var in=new DataInputStream(new BufferedInputStream(Files.newInputStream(Path.of(args[0]))))){
            inputs=new long[in.readInt()][32768];for(var input:inputs)for(int i=0;i<input.length;i++)input[i]=in.readLong();
            ids=new int[in.readInt()];for(int i=0;i<ids.length;i++)ids[i]=in.readInt();
            metadata=new long[in.readInt()];for(int i=0;i<metadata.length;i++)metadata[i]=in.readLong();
        }
        final int[] mappings=ids;
        inputs=Arrays.stream(inputs).filter(input->{for(long value:input)if(mappings[me.cortex.voxy.common.world.other.Mapper.getBlockId(value)]<0)return false;return true;}).toArray(long[][]::new);
        if(inputs.length==0)throw new AssertionError("No sections have all required models");
        var u=(Unsafe)field(Unsafe.class,"theUnsafe").get(null);var models=(ModelFactory)u.allocateInstance(ModelFactory.class);
        field(ModelFactory.class,"renderMappings").set(models,ids);field(ModelFactory.class,"metadataCache").set(models,metadata);
        var factory=new RenderDataFactory(null,models,false,false);
        var method=RenderDataFactory.class.getDeclaredMethod("prepareSectionData",long[].class);method.setAccessible(true);
        var handle=MethodHandles.lookup().unreflect(method).bindTo(factory);
        long checksum=0;int calls=12000;
        for(int i=0;i<calls;i++)checksum+=(int)handle.invokeExact(inputs[i%inputs.length]);
        long[] times=new long[9];
        for(int round=0;round<times.length;round++){
            long start=System.nanoTime();for(int i=0;i<calls;i++)checksum+=(int)handle.invokeExact(inputs[i%inputs.length]);times[round]=System.nanoTime()-start;
        }
        Arrays.sort(times);System.out.println("sections="+inputs.length+" calls="+calls+" median_ns="+times[4]/calls+" min_ns="+times[0]/calls+" checksum="+checksum);
        factory.free();
    }
}
