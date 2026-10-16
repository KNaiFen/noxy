import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import me.cortex.voxy.client.compat.SeasonalSnow;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.rendering.ISectionWatcher;
import me.cortex.voxy.client.core.rendering.building.BuiltSection;
import me.cortex.voxy.client.core.rendering.hierachical.NodeManager;
import me.cortex.voxy.client.core.rendering.section.geometry.IGeometryManager;
import me.cortex.voxy.common.util.MemoryBuffer;
import sun.misc.Unsafe;

/** A season change keeps visible geometry and rejects old task/cache results. */
public class SeasonRefreshCheck {
    static Field field(Class<?> c,String n)throws Exception {var f=c.getDeclaredField(n);f.setAccessible(true);return f;}
    public static void main(String[] args)throws Exception {
        var unsafe=(Unsafe)field(Unsafe.class,"theUnsafe").get(null);
        var models=(ModelFactory)unsafe.allocateInstance(ModelFactory.class);
        var appearance=field(ModelFactory.class,"appearance");
        appearance.set(models,new ModelFactory.Appearance(0,null));
        var watched=new HashMap<Long,Integer>();
        var builds=new AtomicInteger();var replacements=new AtomicInteger();var removals=new AtomicInteger();
        var watcher=new ISectionWatcher(){
            public boolean watch(long p,int t){int old=get(p);watched.put(p,old|t);if((t&~old&1)!=0)builds.incrementAndGet();return (t&~old)!=0;}
            public boolean unwatch(long p,int t){int next=get(p)&~t;watched.put(p,next);return next==0;}
            public int get(long p){return watched.getOrDefault(p,0);}
        };
        var geometry=new IGeometryManager(){
            public int uploadSection(BuiltSection s){s.free();return 1;}
            public int uploadReplaceSection(int old,BuiltSection s){replacements.incrementAndGet();s.free();return old;}
            public void removeSection(int id){removals.incrementAndGet();}
            public void downloadAndRemove(int id,Consumer<BuiltSection> callback){}
        };
        var nodes=new NodeManager(1024,geometry,watcher);nodes.setTLNCallbacks(i->{},i->{});
        nodes.insertTopLevelNode(0);
        var initial=new BuiltSection(0,(byte)0,0,new MemoryBuffer(8),new int[8],null);
        initial.stampAppearance(models,0);nodes.processGeometryResult(initial);
        builds.set(0);
        var stale=BuiltSection.empty(0);stale.stampAppearance(models,0);var cached=stale.clone();
        appearance.set(models,new ModelFactory.Appearance(1,null));
        if(stale.isCurrent()||cached.isCurrent())throw new AssertionError("Cached appearance generation lost");
        nodes.processGeometryResult(stale);cached.free();
        if(removals.get()!=0||builds.get()!=1)throw new AssertionError("Stale empty erased geometry or lost rebuild");
        nodes.beginAppearanceRefresh();
        while(nodes.refreshAppearanceBatch(1)){}
        if(builds.get()!=2||removals.get()!=0)throw new AssertionError("Active mesh not scheduled or cleared");
        var intermediate=BuiltSection.empty(0);intermediate.stampAppearance(models,1);
        appearance.set(models,new ModelFactory.Appearance(2,null));nodes.beginAppearanceRefresh();
        nodes.processGeometryResult(intermediate);
        while(nodes.refreshAppearanceBatch(1)){}
        var fresh=new BuiltSection(0,(byte)0,0,new MemoryBuffer(8),new int[8],null);fresh.stampAppearance(models,2);
        nodes.processGeometryResult(fresh);
        if(replacements.get()!=1||removals.get()!=0)throw new AssertionError("Latest replacement lost old geometry");
        nodes.removeTopLevelNode(0);
        nodes.beginAppearanceRefresh();while(nodes.refreshAppearanceBatch(1)){}
        try {SeasonalSnow.runSeasonRefresh(()->{if(!SeasonalSnow.isSeasonRefresh())throw new AssertionError();throw new IllegalStateException();});}
        catch(IllegalStateException expected){}
        if(SeasonalSnow.isSeasonRefresh())throw new AssertionError("Season cause leaked into later reload");
        // One sibling can already be uploaded when a new season arrives; the group must wait again.
        var childType=Class.forName("me.cortex.voxy.client.core.rendering.hierachical.NodeChildRequest");
        var constructor=childType.getDeclaredConstructor(long.class);constructor.setAccessible(true);
        var group=constructor.newInstance(0L);
        var require=childType.getDeclaredMethod("addChildRequirement",int.class);require.setAccessible(true);require.invoke(group,0);
        var set=childType.getDeclaredMethod("setChildMesh",int.class,int.class);set.setAccessible(true);set.invoke(group,0,7);
        var stamp=childType.getDeclaredMethod("stampMesh",int.class,BuiltSection.class);stamp.setAccessible(true);
        var prior=BuiltSection.empty(0);prior.stampAppearance(models,1);stamp.invoke(group,0,prior);
        var invalidate=childType.getDeclaredMethod("invalidateOldMesh",int.class);invalidate.setAccessible(true);
        var satisfied=childType.getDeclaredMethod("isSatisfied");satisfied.setAccessible(true);
        if(!(boolean)invalidate.invoke(group,0)||(boolean)satisfied.invoke(group))throw new AssertionError("Old child group published");
        if((int)set.invoke(group,0,8)!=7)throw new AssertionError("Invalidated child allocation leaked");
        if(!(boolean)satisfied.invoke(group))throw new AssertionError("Replacement child cannot complete group");
        // A pending single request still owns its allocation after its readiness was invalidated.
        var singleType=Class.forName("me.cortex.voxy.client.core.rendering.hierachical.SingleNodeRequest");
        var singleConstructor=singleType.getDeclaredConstructor(long.class);singleConstructor.setAccessible(true);
        var single=singleConstructor.newInstance(0L);
        var singleSet=singleType.getDeclaredMethod("setMesh",int.class);singleSet.setAccessible(true);singleSet.invoke(single,9);
        var singleStamp=singleType.getDeclaredMethod("stampMesh",BuiltSection.class);singleStamp.setAccessible(true);singleStamp.invoke(single,prior);
        var singleInvalidate=singleType.getDeclaredMethod("invalidateOldMesh");singleInvalidate.setAccessible(true);
        var singleMesh=singleType.getDeclaredMethod("getMesh");singleMesh.setAccessible(true);
        if(!(boolean)singleInvalidate.invoke(single)||(int)singleMesh.invoke(single)!=9)throw new AssertionError("Pending single allocation lost");
        var storedStamp=field(singleType,"meshStamp");
        if(storedStamp.get(single)!=null)throw new AssertionError("Invalidated request retained stamp");
        System.out.println("SEASON_REFRESH_PASS old/cache/continuous generations rejected, active mesh replaced in place, removed nodes and cause cleanup");
    }
}
