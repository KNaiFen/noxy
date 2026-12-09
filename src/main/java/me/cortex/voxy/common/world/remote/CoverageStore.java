package me.cortex.voxy.common.world.remote;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicIntegerArray;

/** 32³-section pages. Render reads precomputed counters; disk access belongs to workers. */
public final class CoverageStore {
    // Low three bits describe stored geometry; pending refresh is separate from renderability.
    private static final int STALE_MISSING=5|8;
    private static final int REFRESH_PENDING=16;
    private final DatabaseHandle handle;
    private final CompletableFuture<CoverageDatabase> database;
    private static final Map<Path,DatabaseHandle> databases=new HashMap<>();
    // The legacy path API keeps its own lease until all of its callers release it.
    private static final Map<Path,DatabaseHandle> pathHandles=new HashMap<>();
    private static final class DatabaseHandle implements AutoCloseable {
        final Path path;
        final CompletableFuture<CoverageDatabase> database;
        int references, pathReferences;
        CompletableFuture<Void> closing;
        DatabaseHandle(Path path){
            this.path=path;
            ClassLoader loader=CoverageStore.class.getClassLoader();
            database=CompletableFuture.supplyAsync(()->{
                Thread current=Thread.currentThread();
                ClassLoader previous=current.getContextClassLoader();
                current.setContextClassLoader(loader);
                CoverageDatabase db=null;
                try {
                    db=new CoverageDatabase(path,8L<<20);
                    migrate(path.resolveSibling(path.getFileName().toString().replaceFirst("\\.rocksdb$","")),db);
                    migrateWaterSummary(db);
                    return db;
                } catch (RuntimeException | Error failure) {
                    if(db!=null)try{db.close();}catch(RuntimeException | Error cleanup){if(cleanup!=failure)failure.addSuppressed(cleanup);}
                    synchronized(CoverageStore.class){databases.remove(path,this);}
                    throw failure;
                } finally {
                    current.setContextClassLoader(previous);
                }
            });
        }
        @Override public void close(){
            synchronized(CoverageStore.class){
                if(--references!=0)return;
                closing=new CompletableFuture<>();
            }
            try{
                // Failed opens have already rolled back. Wait outside the map lock.
                var db=database.handle((opened,failure)->opened).join();
                if(db!=null)db.close();
            }finally{
                synchronized(CoverageStore.class){databases.remove(path,this);}
                closing.complete(null);
            }
        }
    }
    private static DatabaseHandle acquireDatabase(Path path,boolean byPath){
        path=path.toAbsolutePath().normalize();
        while(true){
            CompletableFuture<Void> closing;
            synchronized(CoverageStore.class){
                var handle=byPath?pathHandles.get(path):null;
                if(handle==null)handle=databases.get(path);
                if(handle==null){handle=new DatabaseHandle(path);databases.put(path,handle);}
                closing=handle.closing;
                if(closing==null){
                    handle.references++;
                    if(byPath){pathHandles.put(path,handle);handle.pathReferences++;}
                    return handle;
                }
            }
            closing.join();
        }
    }
    public static CompletableFuture<CoverageDatabase> openDatabase(Path path){
        return acquireDatabase(path,true).database;
    }
    public static void closeDatabase(Path path){
        path=path.toAbsolutePath().normalize();
        DatabaseHandle handle;
        synchronized(CoverageStore.class){
            handle=Objects.requireNonNull(pathHandles.get(path),"No coverage database lease for "+path);
            if(--handle.pathReferences==0)pathHandles.remove(path);
        }
        handle.close();
    }
    private volatile it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<Page> pages = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
    private final LinkedHashMap<Long, Page> lru = new LinkedHashMap<>(16,.75f,true);
    private final LinkedHashMap<Long,Directory> directories=new LinkedHashMap<>(16,.75f,true);
    private long directoryReads,directoryMigrations;
    public record DirectoryUsage(long reads,long migrations,int cached){}
    public synchronized DirectoryUsage directoryUsage(){return new DirectoryUsage(directoryReads,directoryMigrations,directories.size());}
    public static final class Directory {
        private static final int FORMAT=0x56444432;
        public final long[] versions=new long[1024];
        public final byte[] levels=new byte[1024];
        final int min,max;
        private byte[][] runs;
        Directory(int min,int max){this.min=min;this.max=max;Arrays.fill(levels,(byte)5);}
        public Stamp column(int slot){return new Stamp(versions[slot],levels[slot]);}
        byte[] encode(){
            if(runs==null){var b=ByteBuffer.allocate(8+1024*9).putInt(min).putInt(max);for(int i=0;i<1024;i++)b.putLong(versions[i]).put(levels[i]);return b.array();}
            int size=12;for(byte[] run:runs)size+=run.length;var b=ByteBuffer.allocate(size).putInt(FORMAT).putInt(min).putInt(max);for(byte[] run:runs)b.put(run);return b.array();
        }
        static Directory decode(byte[] bytes){
            var b=ByteBuffer.wrap(bytes);int min=b.getInt();
            if(min!=FORMAT){var d=new Directory(min,b.getInt());for(int i=0;i<1024;i++){d.versions[i]=b.getLong();d.levels[i]=b.get();}return d;}
            var d=new Directory(b.getInt(),b.getInt());d.runs=new byte[1024][];
            for(int i=0;i<1024;i++){int count=b.get()&255;byte[] run=new byte[1+count*10];run[0]=(byte)count;b.get(run,1,run.length-1);d.runs[i]=run;}
            return d;
        }
        Directory slice(int low,int high){
            if(runs==null)return min==low&&max==high?this:null;
            var d=new Directory(low,high);
            for(int slot=0;slot<1024;slot++){
                var b=ByteBuffer.wrap(runs[slot]);int count=b.get()&255,start=min,level=0;long version=-1;
                for(int n=0;n<count;n++){int end=min+(b.get()&255),value=b.get()&255;long v=b.getLong();if(start<high&&end>low){if(version==-1)version=v;else if(version!=v){version=0;level=5;break;}level=Math.max(level,value);}start=end;}
                d.versions[slot]=Math.max(0,version);d.levels[slot]=(byte)level;
            }
            return d;
        }
        static Directory fromCoverage(byte[] raw,int min){
            var d=new Directory(min,min+32);d.runs=new byte[1024][];var b=ByteBuffer.wrap(raw);
            var run=ByteBuffer.allocate(1+32*10);
            for(int slot=0;slot<1024;slot++){
                run.clear();run.put((byte)0);int count=0,previous=-1;long version=-1;
                for(int y=0;y<32;y++){int at=1+((y<<10)|slot)*9,value=raw[at]&255,level=(value&REFRESH_PENDING)!=0?5:value&7;long v=b.getLong(at+1);
                    if(level!=previous||v!=version){run.put((byte)(y+1)).put((byte)level).putLong(v);count++;previous=level;version=v;}else run.put(1+(count-1)*10,(byte)(y+1));
                }
                run.put(0,(byte)count);d.runs[slot]=Arrays.copyOf(run.array(),run.position());
            }
            return d;
        }
    }
    private final Set<Long> unsafePages = new HashSet<>();
    private final Set<Long> changedPages = new HashSet<>();
    private volatile boolean pressure;
    private final Map<Long,Set<Long>> pendingSaves = new HashMap<>();
    private long meshSequence;
    private long lastCheckpoint;
    private boolean checkpointRunning;
    private int writeDepth;
    private final Map<me.cortex.voxy.common.world.WorldSection,Integer> deferredUpdates=new LinkedHashMap<>();
    private volatile long revision;
    private volatile boolean remote;
    private volatile boolean hasRemoteCoverage;
    private int minY=-4,maxY=20,maxPages=192;
    private volatile int centerX,centerZ,radius=-1;
    public record Usage(int pages,int limit) {}
    private static final class Page {
        long writeRevision;
        final byte[] minimum=new byte[32768];
        final long[] versions=new long[32768];
        final AtomicIntegerArray[] counts=new AtomicIntegerArray[4];
        final AtomicIntegerArray[] blockers=new AtomicIntegerArray[4];
        final AtomicIntegerArray[] coarse=new AtomicIntegerArray[4];
        volatile boolean restricted;
        volatile boolean unsafe;
        volatile boolean failedWrite;
        volatile long explorationRevision;
        final java.util.concurrent.atomic.AtomicLongArray meshes=new java.util.concurrent.atomic.AtomicLongArray(4681);
        // L0 writes always touch a boundary. Coarser nodes keep independent face generations.
        final java.util.concurrent.atomic.AtomicLongArray meshFaces=new java.util.concurrent.atomic.AtomicLongArray((4681-4096)*6);
        final ConcurrentHashMap<Integer,RenderMask> renderMasks=new ConcurrentHashMap<>();
        final BitSet directoryDirty=new BitSet(1024);
        Directory directory;
        Page(){Arrays.fill(minimum,(byte)5);for(int l=1;l<=4;l++){counts[l-1]=new AtomicIntegerArray(32768>>(3*(l+1)));blockers[l-1]=new AtomicIntegerArray(32768>>(3*(l+1)));coarse[l-1]=new AtomicIntegerArray(32768>>(3*(l+1)));}}
    }
    private record RenderMask(long generation,byte children){}
    public CoverageStore(Path path) {
        handle=acquireDatabase(path.resolveSibling(path.getFileName()+".rocksdb"),false);
        database=handle.database;
    }
    public synchronized void height(int min,int max){if(minY!=min||maxY!=max){directories.clear();for(var p:lru.values())p.directory=null;}minY=min;maxY=max;}
    public synchronized void remote(int min,int max,int memoryMiB){height(min,max);maxPages=Math.max(8,(int)(memoryMiB*1048576L/430000));hasRemoteCoverage=true;remote=true;trimTo(maxPages);}
    public synchronized void local(){remote=false;radius=-1;pressure=false;}
    public synchronized void active(int x,int z,int r){centerX=x;centerZ=z;radius=r;}
    public synchronized Usage usage(){return new Usage(lru.size(),maxPages);}
    public boolean pressure(){return pressure;}
    public synchronized boolean overBudget(){return lru.size()>maxPages;}
    public synchronized int stepDown(int requested,int x,int z){
        pressure=false;
        if(radius<0)return limitRadius(requested,x,z);
        return Math.min(limitRadius(requested,x,z),Math.max(0,radius-32));
    }
    /** Reserve a few pages for mesh work at the edge and writes awaiting a checkpoint. */
    public synchronized int limitRadius(int requested,int x,int z){
        int vertical=Math.floorDiv(maxY-1,32)-Math.floorDiv(minY,32)+1;
        int available=Math.max(1,maxPages-Math.max(16,maxPages/20));
        int low=0,high=requested;
        while(low<high){int mid=low+(high-low+1)/2;if(pageCount(mid,x,z,vertical)+pinnedOutside(mid,x,z)<=available)low=mid;else high=mid-1;}
        return low;
    }
    /** The caller supplies its request footprint; the index owns page accounting. */
    public synchronized boolean fitsFootprint(int x,int z,int reach,int renderRadius,java.util.function.LongPredicate includesPage) {
        int available=Math.max(1,maxPages-Math.max(16,maxPages/20)),count=changedPages.size();
        for(int rz=Math.floorDiv(z-reach,32);rz<=Math.floorDiv(z+reach,32);rz++)for(int rx=Math.floorDiv(x-reach,32);rx<=Math.floorDiv(x+reach,32);rx++){
            int px=rx*32,pz=rz*32;long dx=Math.max(Math.max((long)px-x,x-(px+31L)),0),dz=Math.max(Math.max((long)pz-z,z-(pz+31L)),0);
            if(dx*dx+dz*dz<=(long)renderRadius*renderRadius||includesPage.test(node(4,rx,0,rz)))for(int py=Math.floorDiv(minY,32);py<=Math.floorDiv(maxY-1,32);py++)if(!changedPages.contains(node(4,rx,py,rz))&&++count>available)return false;
        }
        return count<=available;
    }
    private int pinnedOutside(int radius,int x,int z){
        int count=0;long squared=(long)radius*radius;
        for(long id:changedPages){
            long px=(long)nx(id)*32,pz=(long)nz(id)*32;
            long dx=Math.max(Math.max(px-x,x-(px+31)),0),dz=Math.max(Math.max(pz-z,z-(pz+31)),0);
            if(dx*dx+dz*dz>squared)count++;
        }
        return count;
    }
    private static long pageCount(int radius,int x,int z,int vertical){
        long count=0,squared=(long)radius*radius;
        for(int pz=Math.floorDiv(z-radius,32);pz<=Math.floorDiv(z+radius,32);pz++){
            long first=(long)pz*32,dz=Math.max(Math.max(first-z,z-(first+31)),0);
            int reach=(int)Math.sqrt(squared-dz*dz),left=Math.floorDiv(x-reach,32),right=Math.floorDiv(x+reach,32);
            count+=right-left+1;
        }
        return count*vertical;
    }
    public boolean remote(){return remote;}
    public long revision(){return revision;}
    private static int meshIndex(long node){int l=(int)(node>>>60),w=16>>l,offset=(32768-(32768>>(3*l)))/7;return offset+((ny(node)&(w-1))*w+(nz(node)&(w-1)))*w+(nx(node)&(w-1));}
    public long meshGeneration(long node){int l=(int)(node>>>60);Page p=pages.get(pageKey(nx(node)<<(l+1),ny(node)<<(l+1),nz(node)<<(l+1)));return p==null?0:p.meshes.get(meshIndex(node));}
    /** Only the facing boundary is read from a neighbour; its interior cannot change the mesh. */
    public long neighborMeshGeneration(long position, int face) {
        int l=(int)(position>>>60),axis=face>>1,offset=(face&1)==0?-1:1;
        long neighbor=node(l,nx(position)+(axis==0?offset:0),ny(position)+(axis==1?offset:0),nz(position)+(axis==2?offset:0));
        if(l==0)return meshGeneration(neighbor);
        Page p=pages.get(pageKey(nx(neighbor)<<(l+1),ny(neighbor)<<(l+1),nz(neighbor)<<(l+1)));
        return p==null?0:p.meshFaces.get((meshIndex(neighbor)-4096)*6+(face^1));
    }
    /** Mesh workers must restore persisted split restrictions before publishing their first mesh. */
    public void prepareMesh(long node){
        int l=(int)(node>>>60);if(l==0)return;
        int x=nx(node)<<(l+1),y=ny(node)<<(l+1),z=nz(node)<<(l+1);
        int width=2<<l;
        long dx=Math.max(Math.max((long)x-centerX,(long)centerX-(x+width-1)),0);
        long dz=Math.max(Math.max((long)z-centerZ,(long)centerZ-(z+width-1)),0);
        if(remote&&radius>=0&&(radius==0||dx*dx+dz*dz>(long)radius*radius))return;
        if(pages.containsKey(pageKey(x,y,z)))return;
        long started=RemoteLodDiagnostics.start();
        try{synchronized(this){page(x,y,z,true);}}finally{RemoteLodDiagnostics.end(RemoteLodDiagnostics.Metric.CLIENT_COVERAGE_MESH_LOAD,started);}
        if(RemoteLodDiagnostics.mesh())RemoteLodDiagnostics.log("CLIENT mesh_coverage_load node={} level={} page={} can_split={} elapsed_ms={}",node,l,pageKey(x,y,z),canSplit(node),started==0?0:RemoteLodDiagnostics.millis(System.nanoTime()-started));
    }
    public void meshBegin(int x,int z,int min,int max){if(writeDepth==0)meshToggle(x,z,min,max);writeDepth++;}
    public void meshEnd(int x,int z,int min,int max){if(--writeDepth==0)meshToggle(x,z,min,max);}
    public synchronized boolean deferUpdate(me.cortex.voxy.common.world.WorldSection section,int flags,int neighbors){
        if(writeDepth==0)return false;
        if(!deferredUpdates.containsKey(section))section.acquire();
        deferredUpdates.merge(section,flags|(neighbors<<8),(a,b)->a|b);return true;
    }
    public void meshEnd(me.cortex.voxy.common.world.WorldEngine world,int x,int z,int min,int max){
        meshEnd(x,z,min,max);
        if(writeDepth!=0)return;
        try{for(var entry:deferredUpdates.entrySet())world.markDirty(entry.getKey(),entry.getValue()&255,entry.getValue()>>>8);}
        finally{for(var section:deferredUpdates.keySet())section.release();deferredUpdates.clear();}
    }
    private void meshToggle(int x,int z,int min,int max){
        if(min>=max)return;
        // Load every page before making any mesh generation odd.
        int first=min>>5,last=(max-1)>>5;
        Page firstPage=page(x,min,z);
        Page[] otherPages=first==last?null:new Page[last-first];
        for(int py=first+1;py<=last;py++)otherPages[py-first-1]=page(x,py<<5,z);
        for(int l=0;l<=4;l++)for(int y=min>>(l+1);y<=((max-1)>>(l+1));y++){
            // Every node spans a power-of-two divisor of the page height (32).
            int py=y>>(4-l);
            Page p=py==first?firstPage:otherPages[py-first-1];
            long k=node(l,x>>(l+1),y,z>>(l+1));
            int i=meshIndex(k);
            long generation=(++meshSequence<<1)|((p.meshes.get(i)&1)^1);p.meshes.set(i,generation);
            if(l==0)continue;
            int mask=(2<<l)-1,low=y<<(l+1),high=low+mask,faces=0;
            if((x&mask)==0)faces|=1;if((x&mask)==mask)faces|=2;
            if(min<=low)faces|=4;if(max>high)faces|=8;
            if((z&mask)==0)faces|=16;if((z&mask)==mask)faces|=32;
            for(int face=0;face<6;face++)if((faces&(1<<face))!=0)p.meshFaces.set((i-4096)*6+face,generation);
        }
    }
    public static long node(int l,int x,int y,int z){return ((long)l<<60)|((long)(y&255)<<52)|((long)(z&0xffffff)<<28)|((long)(x&0xffffff)<<4);}
    public static long group(int x,int y,int z){return node(1,x>>2,y>>2,z>>2);}
    public static long bit(int x,int y,int z){return 1L<<((x&3)|((z&3)<<2)|((y&3)<<4));}
    static long pageKey(int x,int y,int z){return node(4,x>>5,y>>5,z>>5);}
    private static int index(int x,int y,int z){return (x&31)|((z&31)<<5)|((y&31)<<10);}
    private static int nx(long k){return (int)((k<<36)>>40);}
    private static int ny(long k){return (int)((k<<4)>>56);}
    private static int nz(long k){return (int)((k<<12)>>40);}
    private static byte[] key(long id){return ByteBuffer.allocate(9).put((byte)1).putLong(id).array();}
    private static byte[] guard(long id){return ByteBuffer.allocate(9).put((byte)3).putLong(id).array();}
    private static byte[] directoryKey(long id){return ByteBuffer.allocate(9).put((byte)4).putLong(id).array();}
    private Directory pageDirectory(long id,Page p){
        int low=Math.max(minY,ny(id)*32),high=Math.min(maxY,ny(id)*32+32);
        if(p.directory==null){p.directory=new Directory(low,high);p.directoryDirty.set(0,1024);}
        for(int slot=p.directoryDirty.nextSetBit(0);slot>=0;slot=p.directoryDirty.nextSetBit(slot+1)){
            long version=-1;int level=0;
            for(int y=low;y<high;y++){int i=((y&31)<<10)|slot;long v=p.versions[i];if(version==-1)version=v;else if(version!=v){level=5;version=0;break;}level=Math.max(level,(p.minimum[i]&REFRESH_PENDING)!=0?5:p.minimum[i]&7);}
            p.directory.versions[slot]=Math.max(0,version);p.directory.levels[slot]=(byte)level;
        }
        p.directoryDirty.clear();return p.directory;
    }
    /** Does not create render pages. A null result asks the scheduler to migrate one legacy page. */
    public synchronized Directory directory(int rx,int rz,boolean migrate){
        var result=new Directory(minY,maxY);boolean first=true;
        for(int py=Math.floorDiv(minY,32);py<=Math.floorDiv(maxY-1,32);py++){
            long id=node(4,rx,py,rz);int low=Math.max(minY,py*32),high=Math.min(maxY,py*32+32);
            Page p=lru.get(id);Directory d=p==null?directories.get(id):pageDirectory(id,p);
            if(d==null){
                directoryReads++;var db=database.join();byte[] unsafe=db.get(guard(id)),bytes=db.get(directoryKey(id));
                if(unsafe!=null&&unsafe[0]!=0)d=new Directory(low,high);
                else if(bytes!=null)d=Directory.decode(bytes).slice(low,high);
                if(d==null){
                    if(!migrate&&db.contains(key(id)))return null;
                    byte[] raw=migrate?db.get(key(id)):null;
                    d=new Directory(low,high);
                    if(raw!=null){
                        var full=Directory.fromCoverage(raw,py*32);d=full.slice(low,high);
                        db.put(directoryKey(id),full.encode());directoryMigrations++;
                        cacheDirectory(id,d);
                        return null; // Bound legacy reconstruction to one vertical page per task.
                    }
                    db.put(directoryKey(id),d.encode());
                }
                cacheDirectory(id,d);
            }
            for(int i=0;i<1024;i++){
                if(first){result.versions[i]=d.versions[i];result.levels[i]=d.levels[i];}
                else if(result.versions[i]!=d.versions[i]){result.versions[i]=0;result.levels[i]=5;}
                else result.levels[i]=(byte)Math.max(result.levels[i],d.levels[i]);
            }
            first=false;
        }
        return result;
    }
    private void cacheDirectory(long id,Directory d){directories.put(id,d);while(directories.size()>maxPages*2)directories.remove(directories.keySet().iterator().next());}
    public synchronized Stamp directoryColumn(int x,int z){
        long version=-1;int level=0,slot=(x&31)|((z&31)<<5);
        for(int py=Math.floorDiv(minY,32);py<=Math.floorDiv(maxY-1,32);py++){
            long id=node(4,x>>5,py,z>>5);Page p=lru.get(id);Directory d=p==null?directories.get(id):pageDirectory(id,p);
            if(d==null)return new Stamp(0,5);
            if(version==-1)version=d.versions[slot];else if(version!=d.versions[slot])return new Stamp(0,5);
            level=Math.max(level,d.levels[slot]);
        }
        return new Stamp(Math.max(0,version),level);
    }
    private Page page(int x,int y,int z){return page(x,y,z,false);}
    private Page page(int x,int y,int z,boolean meshLoad) {
        long id=pageKey(x,y,z);Page p=lru.get(id);if(p!=null)return p;
        trimTo(maxPages-1);
        if(lru.size()>=maxPages){
            pressure=true;
            if(meshLoad)return null;
            // An accepted column may still be saving. Keep its page until the checkpoint can evict it.
        }
        p=new Page();byte[] bytes=database.join().get(key(id));
        if(bytes!=null){var b=ByteBuffer.wrap(bytes);p.restricted=b.get()!=0;for(int i=0;i<32768;i++){p.minimum[i]=b.get();p.versions[i]=b.getLong();if(p.minimum[i]==5&&p.versions[i]!=0)p.minimum[i]=STALE_MISSING;}}
        byte[] unsafe=database.join().get(guard(id));if(unsafe!=null&&unsafe[0]!=0){Arrays.fill(p.minimum,(byte)STALE_MISSING);p.restricted=true;p.unsafe=true;}
        if(remote)for(int cy=0;cy<32;cy++)if((y&~31)+cy<minY||(y&~31)+cy>=maxY)Arrays.fill(p.minimum,cy*1024,(cy+1)*1024,(byte)32);
        for(int cy=0;cy<32;cy++)for(int cz=0;cz<32;cz++)for(int cx=0;cx<32;cx++) {
            int i=index(cx,cy,cz),value=p.minimum[i]&255,m=value&7;
            for(int l=1;l<=4;l++){int c=counter(cx,cy,cz,l);if(m<l)p.counts[l-1].incrementAndGet(c);if(blocksSplit(value,l))p.blockers[l-1].incrementAndGet(c);if(coarse(value,l))p.coarse[l-1].incrementAndGet(c);}
        }
        lru.put(id,p);var next=new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>(pages);next.put(id,p);pages=next;
        RemoteLodDiagnostics.count(bytes==null?RemoteLodDiagnostics.Metric.CLIENT_COVERAGE_NEW_PAGE:RemoteLodDiagnostics.Metric.CLIENT_COVERAGE_DISK_PAGE);
        if(RemoteLodDiagnostics.mesh())RemoteLodDiagnostics.log("CLIENT coverage_page page={} x={} y={} z={} source={} unsafe={} restricted={}",id,x&~31,y&~31,z&~31,bytes==null?"missing":"disk",unsafe!=null&&unsafe[0]!=0,p.restricted);
        return p;
    }
    private static int counter(int x,int y,int z,int l){int w=32>>(l+1);return (((y&31)>>(l+1))*w+((z&31)>>(l+1)))*w+((x&31)>>(l+1));}
    // Untouched space has no previous terrain to lose; coarse or invalidated data does.
    private static boolean blocksSplit(int value,int level){return (value&7)>=level&&value!=5;}
    private static boolean coarse(int value,int level){return (value&7)>=level&&(value&7)<=4;}
    private static void set(Page p,int x,int y,int z,int value,long version) {
        p.writeRevision++;
        int i=index(x,y,z),before=p.minimum[i]&255,old=before&7,m=value&7;p.minimum[i]=(byte)value;p.versions[i]=version;p.directoryDirty.set(i&1023);
        for(int l=1;l<=4;l++){
            int c=counter(x,y,z,l);if((old<l)!=(m<l))p.counts[l-1].addAndGet(c,m<l?1:-1);
            boolean blocked=blocksSplit(value,l);if(blocksSplit(before,l)!=blocked)p.blockers[l-1].addAndGet(c,blocked?1:-1);
            if(coarse(before,l)!=coarse(value,l))p.coarse[l-1].addAndGet(c,coarse(value,l)?1:-1);
        }
    }
    public boolean canSplit(long k) {
        int l=(int)(k>>>60);if(l==0)return false;
        int x=nx(k)<<(l+1),y=ny(k)<<(l+1),z=nz(k)<<(l+1);Page p=pages.get(pageKey(x,y,z));
        if(p==null){
            if(remote)return false;
            if(!hasRemoteCoverage)return true;
            synchronized(this){p=page(x,y,z,true);}
            if(p==null)return false;
        }
        if(p.failedWrite)return false;
        if(!remote&&!p.restricted)return true;
        return p.blockers[l-1].get(counter(x,y,z,l))==0;
    }
    /** A stale Voxy snapshot blocks only until its cached child sections are proven to exist. */
    public boolean blockedOnlyByStale(long k){
        int l=(int)(k>>>60);if(l==0)return false;
        int x=nx(k)<<(l+1),y=ny(k)<<(l+1),z=nz(k)<<(l+1);Page p=pages.get(pageKey(x,y,z));
        if(p==null||p.unsafe||p.failedWrite)return false;
        int c=counter(x,y,z,l),blocked=p.blockers[l-1].get(c);
        return blocked>0&&p.coarse[l-1].get(c)==0;
    }
    public int missingBlockers(long k){
        int l=(int)(k>>>60);if(l==0)return 0;
        int x=nx(k)<<(l+1),y=ny(k)<<(l+1),z=nz(k)<<(l+1);Page p=pages.get(pageKey(x,y,z));
        return p==null?0:p.blockers[l-1].get(counter(x,y,z,l));
    }
    public void acceptedMeshChildren(long node,long generation,byte children){
        int l=(int)(node>>>60),x=nx(node)<<(l+1),y=ny(node)<<(l+1),z=nz(node)<<(l+1);
        Page p=pages.get(pageKey(x,y,z));
        if(p!=null&&p.meshes.get(meshIndex(node))==generation&&(generation&1)==0)p.renderMasks.put(meshIndex(node),new RenderMask(generation,children));
    }
    public int cachedMeshChildren(long node){
        int l=(int)(node>>>60),x=nx(node)<<(l+1),y=ny(node)<<(l+1),z=nz(node)<<(l+1);
        Page p=pages.get(pageKey(x,y,z));if(p==null)return -1;
        var mask=p.renderMasks.get(meshIndex(node));
        return mask!=null&&mask.generation==p.meshes.get(meshIndex(node))?mask.children&255:-1;
    }
    public synchronized boolean hasFull(int x,int y,int z){return (page(x,y,z).minimum[index(x,y,z)]&(7|REFRESH_PENDING))==0;}
    public synchronized boolean hasFull(int x,int y,int z,long version){Page p=page(x,y,z);int i=index(x,y,z);return p.versions[i]==version&&(p.minimum[i]&(7|REFRESH_PENDING))==0;}
    public boolean hasColumn(int x,int z,int min,int max) {
        for(int y=min;y<max;y++){Page p=pages.get(pageKey(x,y,z));if(p==null||(p.minimum[index(x,y,z)]&(7|REFRESH_PENDING))!=0)return false;}return true;
    }
    public synchronized boolean changedSince(int x,int y,int z,long before){Page p=pages.get(pageKey(x,y,z));return p!=null&&p.explorationRevision>before;}
    public synchronized void markFull(int x,int y,int z,boolean background){Page p=page(x,y,z);set(p,x,y,z,0,0);if(!background)p.explorationRevision=++revision;}
    public synchronized boolean accepts(int x,int y,int z,long version,int level) {
        Page p=page(x,y,z);int i=index(x,y,z);return version>p.versions[i]||version==p.versions[i]&&((p.minimum[i]&REFRESH_PENDING)!=0||level<=(p.minimum[i]&7));
    }
    /** Inspect actual sections; a whole-column Stamp loses mixed-version detail. */
    public synchronized int conflicts(int x,int z,int min,int max,long version){int count=0;for(int y=min;y<max;y++){Page p=page(x,y,z);if(p.versions[index(x,y,z)]>version)count++;}return count;}
    /** Persist restrictions before voxel mutation. Completion waits for confirmed Voxy shutdown saves. */
    public synchronized void restrict(int x,int z,int min,int max,long version) {
        restrict(x,z,min,max,version,false);
    }
    /** A matched server data reply may replace an older-world column even when its revision is lower. */
    public synchronized void restrict(int x,int z,int min,int max,long version,boolean authoritative) {
        boolean changes=false;
        for(int y=min;y<max;y++){Page p=page(x,y,z);long before=p.versions[index(x,y,z)];if(version!=before&&(authoritative||version>before)){changes=true;break;}}
        if(!changes)return;
        beginWrite(x,z,min,max);
        meshBegin(x,z,min,max);
        try{
        for(int y=min;y<max;y++){Page p=page(x,y,z);int i=index(x,y,z);if(version==p.versions[i]||!authoritative&&version<p.versions[i])continue;int previous=p.minimum[i]&255;set(p,x,y,z,(previous&7)<5?previous|REFRESH_PENDING:previous,version);p.restricted=true;}
        }finally{meshEnd(x,z,min,max);}
    }
    public synchronized void beginWrite(int x,int z,int min,int max){
        if(min>=max)return;
        int first=min>>5,last=(max-1)>>5,py=first;
        for(;py<=last;py++){
            Long id=node(4,x>>5,py,z>>5);
            if(!changedPages.contains(id)||!unsafePages.contains(id)||lru.get(id)==null)break;
        }
        if(py>last){
            // Even before voxel mutation, invalidate any checkpoint snapshot of these pages.
            for(py=first;py<=last;py++)pages.get(node(4,x>>5,py,z>>5)).writeRevision++;
            return;
        }
        var batch=new HashMap<byte[],byte[]>();
        var pinned=new ArrayList<Long>();
        var guarded=new ArrayList<Long>();
        var involved=new ArrayList<Page>();
        try {
            for(py=first;py<=last;py++){
                int y=py<<5;long id=pageKey(x,y,z);
                involved.add(page(x,y,z));
                if(changedPages.add(id))pinned.add(id);
                if(!unsafePages.contains(id)){guarded.add(id);batch.put(guard(id),new byte[]{1});}
            }
            if(!batch.isEmpty()){var db=database.join();db.batch(batch);db.sync();}
        }catch(RuntimeException | Error failure){
            changedPages.removeAll(pinned);
            throw failure;
        }
        unsafePages.addAll(guarded);
        for(var p:involved)p.writeRevision++;
    }
    synchronized void unconfirmed(long id){
        // A save callback can confirm its own node, but cannot confirm the rest of an aborted mip chain.
        if(changedPages.contains(id))lru.get(id).failedWrite=true;
    }
    public synchronized void received(int x,int y,int z,long version,int level,boolean air){Page p=page(x,y,z);set(p,x,y,z,level|(air?32:0),version);p.restricted=true;}
    public synchronized void awaitingSave(long node){int l=(int)(node>>>60);long id=pageKey(nx(node)<<(l+1),ny(node)<<(l+1),nz(node)<<(l+1));pendingSaves.computeIfAbsent(id,k->new HashSet<>()).add(node);}
    public synchronized boolean saved(long node,long generation){long current=meshGeneration(node);if(generation!=current){if(RemoteLodDiagnostics.verbose())RemoteLodDiagnostics.log("CLIENT save_stale node={} saved_generation={} current_generation={}",node,generation,current);return false;}int l=(int)(node>>>60);var pending=pendingSaves.get(pageKey(nx(node)<<(l+1),ny(node)<<(l+1),nz(node)<<(l+1)));if(pending!=null)pending.remove(node);return true;}
    public void checkpointIfDue(Runnable flushVoxels){
        synchronized(this){
            if(changedPages.isEmpty()){
                if(lru.size()>maxPages)trimTo(maxPages);
                return;
            }
            long now=System.nanoTime();
            long interval=pressure||lru.size()>maxPages||changedPages.size()>=Math.max(16,maxPages/4)
                    ?1_000_000_000L:5_000_000_000L;
            if(checkpointRunning||now-lastCheckpoint<interval)return;
            lastCheckpoint=now;
        }
        checkpoint(flushVoxels);
    }
    /** Keep pages unsafe until their unchanged snapshot and preceding voxel writes are durable. */
    public void checkpoint(Runnable flushVoxels){
        var ready=new HashMap<Long,Long>();
        synchronized(this){
            if(checkpointRunning)return;
            for(long id:changedPages){var pending=pendingSaves.get(id);var p=lru.get(id);if(!p.failedWrite&&(pending==null||pending.isEmpty()))ready.put(id,p.writeRevision);}
            if(ready.isEmpty()){trimTo(maxPages);return;}
            checkpointRunning=true;
        }
        long checkpoint=RemoteLodDiagnostics.start();
        try{
            long started=RemoteLodDiagnostics.start();
            try{flushVoxels.run();}finally{RemoteLodDiagnostics.end(RemoteLodDiagnostics.Metric.CLIENT_STORAGE_FLUSH,started);}
            var db=database.join();var batch=new HashMap<byte[],byte[]>();
            for(var it=ready.entrySet().iterator();it.hasNext();){
                var entry=it.next();long id=entry.getKey();byte[] raw;
                // Snapshot one page at a time; disk I/O and directory encoding do not hold coverage.
                synchronized(this){
                    Page p=lru.get(id);
                    if(p.failedWrite||p.writeRevision!=entry.getValue()){it.remove();continue;}
                    raw=encode(p);
                }
                batch.put(key(id),raw);batch.put(directoryKey(id),Directory.fromCoverage(raw,ny(id)*32).encode());
                if(batch.size()>=32){db.batch(batch);batch.clear();}
            }
            if(!batch.isEmpty())db.batch(batch);
            db.sync();
            synchronized(this){
                batch.clear();
                for(var it=ready.entrySet().iterator();it.hasNext();){
                    var entry=it.next();long id=entry.getKey();var pending=pendingSaves.get(id);
                    var p=lru.get(id);
                    if(p.failedWrite||p.writeRevision!=entry.getValue()||pending!=null&&!pending.isEmpty()){it.remove();continue;}
                    batch.put(guard(id),new byte[]{0});
                }
                // This marker may reach disk later: losing it only leaves the page unsafe.
                // A subsequent beginWrite must sync guard=1 before changing any voxels.
                if(!batch.isEmpty())db.batch(batch);
                for(long id:ready.keySet()){changedPages.remove(id);unsafePages.remove(id);pendingSaves.remove(id);directories.remove(id);}
                trimTo(maxPages);
            }
        }finally{
            RemoteLodDiagnostics.end(RemoteLodDiagnostics.Metric.CLIENT_COVERAGE_CHECKPOINT,checkpoint);
            synchronized(this){checkpointRunning=false;}
        }
    }
    private void trimTo(int limit){
        if (lru.size() <= limit) return;
        it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<Page> next = null;
        var iterator = lru.entrySet().iterator();
        while (lru.size() > limit && iterator.hasNext()) {
            long id = iterator.next().getKey();
            if (changedPages.contains(id)) continue;
            if (remote && radius >= 0) {
                int px = nx(id) * 32, pz = nz(id) * 32;
                long dx = Math.max(Math.max(px - centerX, centerX - (px + 31)), 0);
                long dz = Math.max(Math.max(pz - centerZ, centerZ - (pz + 31)), 0);
                if (dx * dx + dz * dz <= (long) radius * radius) continue;
            }
            if (next == null) next = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>(pages);
            next.remove(id);
            iterator.remove();
        }
        if (next != null) pages = next;
    }
    public record Stamp(long version,int level){}
    public synchronized Stamp column(int x,int z,int min,int max) {
        long version=-1;int level=0;
        for(int y=min;y<max;y++){Page p=page(x,y,z);int i=index(x,y,z);if(version==-1)version=p.versions[i];else if(version!=p.versions[i])return new Stamp(0,5);level=Math.max(level,(p.minimum[i]&REFRESH_PENDING)!=0?5:p.minimum[i]&7);}
        return new Stamp(Math.max(0,version),level);
    }
    public synchronized boolean fullGroup(long k){int x=nx(k)*4,y=ny(k)*4,z=nz(k)*4;Page p=page(x,y,z);return p.counts[0].get(counter(x,y,z,1))==64;}
    public synchronized boolean isCoarse(long k){return page(nx(k)*4,ny(k)*4,nz(k)*4).restricted;}
    private static byte[] encode(Page p){var b=ByteBuffer.allocate(1+32768*9).put((byte)(p.restricted?1:0));for(int i=0;i<32768;i++)b.put(p.minimum[i]).putLong(p.versions[i]);return b.array();}
    public synchronized void saveAfterWorldClosed(){
        try(var release=handle){
            var db=database.join();var batch=new HashMap<byte[],byte[]>();
            for(var e:lru.entrySet()){
                long id=e.getKey();var p=e.getValue();var pending=pendingSaves.get(id);
                if(pending!=null&&!pending.isEmpty()){
                    if(RemoteLodDiagnostics.enabled())for(long node:pending)RemoteLodDiagnostics.log("CLIENT close_unconfirmed page={} node={} current_generation={}",id,node,meshGeneration(node));
                    continue;
                }
                // A failed guard sync may have reached disk without ever pinning the page.
                if(p.failedWrite||!changedPages.contains(id))continue;
                byte[] raw=encode(p);batch.put(key(id),raw);batch.put(directoryKey(id),Directory.fromCoverage(raw,ny(id)*32).encode());batch.put(guard(id),new byte[]{0});
                if(batch.size()>=32){db.batch(batch);batch.clear();}
            }
            if(!batch.isEmpty())db.batch(batch);
        }finally{clearPages();}
    }
    public synchronized void closeUnconfirmed(){try{handle.close();}finally{clearPages();}}
    private void clearPages(){pages=new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();lru.clear();directories.clear();}
    public record RebuildProgress(long sections,long pages){}
    /** Explicit worker-only pass over actual Voxy storage, independent of old completion markers. */
    public RebuildProgress rebuildIndex(me.cortex.voxy.common.world.WorldEngine world,java.util.function.BooleanSupplier cancelled,java.util.function.Consumer<RebuildProgress> progress){
        var db=database.join();var found=new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<it.unimi.dsi.fastutil.longs.LongArrayList>();long reported=System.nanoTime();
        world.storage.iteratePositions(-1,node->{
            if(cancelled.getAsBoolean())throw new CancellationException();
            int level=(int)(node>>>60);if(level>4)return;
            long id=pageKey(nx(node)<<(level+1),ny(node)<<(level+1),nz(node)<<(level+1));
            found.computeIfAbsent(id,k->new it.unimi.dsi.fastutil.longs.LongArrayList()).add(node);
        });
        // Include coverage-only AIR pages and replace even an existing but incorrect directory.
        byte[] after=null;
        do{
            if(cancelled.getAsBoolean())throw new CancellationException();
            var batch=db.keys(1,after,64);
            for(byte[] key:batch.keys()){found.putIfAbsent(ByteBuffer.wrap(key,1,8).getLong(),null);after=key;}
            if(batch.exhausted())break;
        }while(true);
        long rebuilt=0,loadedSections=0;
        var entries=found.long2ObjectEntrySet().iterator();
        while(entries.hasNext()){
            if(cancelled.getAsBoolean())throw new CancellationException();
            var entry=entries.next();byte[] minimum=null;var nodes=entry.getValue();
            if(nodes!=null){
                minimum=new byte[32768];Arrays.fill(minimum,(byte)5);
                for(int n=0;n<nodes.size();n++){
                    if(cancelled.getAsBoolean())throw new CancellationException();
                    long node=nodes.getLong(n);int level=(int)(node>>>60);
                    var section=me.cortex.voxy.common.world.WorldSection._createRawUntrackedUnsafeSection(level,nx(node),ny(node),nz(node));section.acquire();
                    try{
                        int loaded=world.storage.loadSection(section);
                        if(loaded<0)throw new IllegalStateException("无法读取 Voxy LOD："+me.cortex.voxy.common.world.WorldEngine.pprintPos(node));
                        if(loaded!=0)continue;
                        int x=nx(node)<<(level+1),y=ny(node)<<(level+1),z=nz(node)<<(level+1);
                        // Voxy has no mask for ingested AIR. Only an octant with geometry proves coverage.
                        long[] data=section._unsafeGetRawDataArray();
                        for(int bit=0;bit<8;bit++){
                            int base=((bit&1)<<4)|((bit&2)<<8)|((bit&4)<<12);boolean occupied=false;
                            for(int by=0;by<16&&!occupied;by++)for(int bz=0;bz<16&&!occupied;bz++)for(int bx=0;bx<16;bx++)if(!me.cortex.voxy.common.world.other.Mapper.isAir(data[base+(by<<10)+(bz<<5)+bx])){occupied=true;break;}
                            if(!occupied)continue;
                            int cx=x+((bit&1)<<level),cy=y+(((bit>>2)&1)<<level),cz=z+(((bit>>1)&1)<<level),span=1<<level;
                            for(int sy=cy;sy<cy+span;sy++)for(int sz=cz;sz<cz+span;sz++)for(int sx=cx;sx<cx+span;sx++){int i=index(sx,sy,sz);minimum[i]=(byte)Math.min(minimum[i],level);}
                        }
                        loadedSections++;
                    }finally{section.release();}
                    long now=System.nanoTime();if(now-reported>=TimeUnit.SECONDS.toNanos(5)){reported=now;progress.accept(new RebuildProgress(loadedSections,rebuilt));}
                }
            }
            if(cancelled.getAsBoolean())throw new CancellationException();
            rebuildPage(entry.getLongKey(),minimum);rebuilt++;entries.remove();
            long now=System.nanoTime();if(now-reported>=TimeUnit.SECONDS.toNanos(5)){reported=now;progress.accept(new RebuildProgress(loadedSections,rebuilt));}
        }
        if(cancelled.getAsBoolean())throw new CancellationException();
        db.sync();return new RebuildProgress(loadedSections,rebuilt);
    }
    private synchronized void rebuildPage(long id,byte[] minimum){
        // Merge each page with the latest live data. Never clear unconfirmed writes or their guard.
        var db=database.join();Page live=lru.get(id);byte[] unsafe=db.get(guard(id));
        boolean guarded=changedPages.contains(id)||unsafe!=null&&unsafe[0]!=0;
        byte[] raw=live==null?db.get(key(id)):encode(live);
        if(raw==null){raw=new byte[1+32768*9];for(int i=0;i<32768;i++)raw[1+i*9]=5;}
        boolean changed=false;
        if(!guarded&&minimum!=null){
            raw[0]=1; // Missing coarse children must keep their stored parent visible.
            for(int i=0;i<32768;i++)if((raw[1+i*9]&255)==5&&minimum[i]<5){raw[1+i*9]=(byte)(minimum[i]|REFRESH_PENDING);changed=true;if(live!=null&&(ny(id)*32+(i>>10)>=minY&&ny(id)*32+(i>>10)<maxY))set(live,i&31,i>>10,(i>>5)&31,minimum[i]|REFRESH_PENDING,live.versions[i]);}
        }
        if(live!=null&&minimum!=null&&!guarded){live.restricted=true;live.renderMasks.clear();}
        var batch=new HashMap<byte[],byte[]>();
        if(!guarded)batch.put(key(id),raw);
        batch.put(directoryKey(id),Directory.fromCoverage(raw,ny(id)*32).encode());db.batch(batch);directories.remove(id);
        if(live!=null){live.directory=null;live.directoryDirty.set(0,1024);}
        if(changed)revision++;
        if(changed&&live!=null){
            // Reject meshes built before the recovered coarse restrictions were known.
            long generation=++meshSequence<<1;
            for(int i=0;i<live.meshes.length();i++)live.meshes.set(i,generation);
            for(int i=0;i<live.meshFaces.length();i++)live.meshFaces.set(i,generation);
        }
    }
    private static void migrateWaterSummary(CoverageDatabase db) {
        byte[] marker = {5,3};
        if (db.contains(marker)) return;
        byte[] after = null;
        while (true) {
            var page = db.keys(1, after, 16);
            var batch = new HashMap<byte[], byte[]>();
            for (byte[] key : page.keys()) {
                byte[] raw = db.get(key);
                for (int i = 0; i < 32768; i++) {
                    int at = 1 + i * 9;
                    if ((raw[at] & 7) < 5) raw[at] |= REFRESH_PENDING;
                }
                long id = ByteBuffer.wrap(key, 1, 8).getLong();
                batch.put(key, raw);
                batch.put(directoryKey(id), Directory.fromCoverage(raw, ny(id) * 32).encode());
                after = key;
            }
            db.batch(batch);
            if (page.exhausted()) break;
        }
        db.put(marker, new byte[]{1});
        db.sync();
    }

    private static void migrate(Path path,CoverageDatabase db) {
        if(!Files.exists(path)||db.get(new byte[]{2})!=null)return;
        try(var in=new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
            if(in.readInt()!=0x56444331)throw new IOException("Unknown coverage format");
            var old=new HashMap<Long,Page>();int count=in.readInt();
            for(int n=0;n<count;n++){long k=in.readLong(),bits=in.readLong();int x=nx(k)*4,y=ny(k)*4,z=nz(k)*4;Page p=old.computeIfAbsent(pageKey(x,y,z),v->new Page());for(int i=0;i<64;i++)if((bits&(1L<<i))!=0)p.minimum[index(x+(i&3),y+(i>>4),z+((i>>2)&3))]=0;}
            count=in.readInt();for(int n=0;n<count;n++){long k=in.readLong();in.readByte();old.computeIfAbsent(pageKey(nx(k)*4,ny(k)*4,nz(k)*4),v->new Page()).restricted=true;}
            for(var e:old.entrySet())db.put(key(e.getKey()),encode(e.getValue()));db.put(new byte[]{2},new byte[]{1});db.sync();
        }catch(IOException e){throw new UncheckedIOException("Coverage migration failed",e);}
    }
}
