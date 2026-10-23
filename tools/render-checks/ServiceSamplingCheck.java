import me.cortex.voxy.common.thread.*;
import java.lang.reflect.*;

public final class ServiceSamplingCheck {
    static Field field(Class<?> type,String name)throws Exception{var f=type.getDeclaredField(name);f.setAccessible(true);return f;}
    public static void main(String[] args)throws Exception{
        var manager=new ServiceManager(i->{});long[] counts=new long[3];var services=new Service[4];
        for(int i=0;i<3;i++){final int index=i;services[i]=manager.createServiceNoCleanup(()->()->{counts[index]++;services[index].execute();},new long[]{1,3,6}[i]);services[i].execute();}
        services[3]=manager.createServiceNoCleanup(()->()->{throw new AssertionError("empty service ran");},1000);
        var ctx=((ThreadLocal<?>)field(ServiceManager.class,"accelerationContext").get(manager)).get();field(ctx.getClass(),"seed").setLong(ctx,12345);
        var rand=ctx.getClass().getDeclaredMethod("rand",long.class);rand.setAccessible(true);
        for(long size:new long[]{1,2,3,100,Long.MAX_VALUE})for(int i=0;i<20000;i++){long value=(long)rand.invoke(ctx,size);if(value<0||value>=size)throw new AssertionError("sample out of range");}
        field(ctx.getClass(),"shiftFactor").setInt(ctx,Integer.MAX_VALUE-2);
        for(int i=0;i<1_000_000;i++)if(manager.tryRunAJob()!=0)throw new AssertionError("runnable work skipped");
        for(int i=0;i<3;i++)if(Math.abs(counts[i]/1_000_000.0-new double[]{.1,.3,.6}[i])>.003)throw new AssertionError("weight bias "+java.util.Arrays.toString(counts));
        for(var service:services)service.shutdown();manager.shutdown();
        System.out.println("SERVICE_SAMPLING_PASS unsigned range, cumulative bounds, empty service, shift wrap, 1:3:6 distribution="+java.util.Arrays.toString(counts));
    }
}
