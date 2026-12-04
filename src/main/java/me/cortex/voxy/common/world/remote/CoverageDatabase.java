package me.cortex.voxy.common.world.remote;

import org.rocksdb.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Client coverage keys only; independent of the server's LOD column database. */
public final class CoverageDatabase implements AutoCloseable {
    static {RocksDB.loadLibrary();}
    private final Options options;
    private final RocksDB db;
    private final Cache cache;
    private final WriteOptions writes;

    CoverageDatabase(Path path,long cacheBytes) {
        var rollback = new ArrayDeque<Runnable>();
        try {
            cache = new LRUCache(cacheBytes);
            rollback.push(cache::close);
            options = new Options();
            rollback.push(options::close);
            options.setCreateIfMissing(true).setCompressionType(CompressionType.LZ4_COMPRESSION)
                    .setTableFormatConfig(new BlockBasedTableConfig().setBlockCache(cache))
                    .setMaxOpenFiles(64).setWriteBufferSize(Math.min(cacheBytes/2,16L<<20))
                    .setMaxWriteBufferNumber(2).setMaxBackgroundJobs(2);
            writes = new WriteOptions();
            rollback.push(writes::close);
            Files.createDirectories(path);
            db = RocksDB.open(options,path.toString());
            // Open is the final step; on success the instance owns the database.
        } catch (RocksDBException | IOException | RuntimeException | Error failure) {
            while (!rollback.isEmpty()) {
                try {rollback.pop().run();}
                catch (RuntimeException | Error cleanup) {if (cleanup != failure) failure.addSuppressed(cleanup);}
            }
            if (failure instanceof RuntimeException e) throw e;
            if (failure instanceof Error e) throw e;
            throw new IllegalStateException("Cannot open coverage database " + path, failure);
        }
    }
    public byte[] get(byte[] key) {
        try{return db.get(key);}catch(RocksDBException e){throw new IllegalStateException("Coverage read failed",e);}
    }
    public boolean contains(byte[] key) {
        try{return db.get(key,new byte[0])!=RocksDB.NOT_FOUND;}catch(RocksDBException e){throw new IllegalStateException("Coverage lookup failed",e);}
    }
    public synchronized void put(byte[] key,byte[] value) {
        try{db.put(writes,key,value);}catch(RocksDBException e){throw new IllegalStateException("Coverage write failed",e);}
    }
    public synchronized void batch(Map<byte[],byte[]> entries) {
        try(var batch=new WriteBatch()){
            for(var entry:entries.entrySet())batch.put(entry.getKey(),entry.getValue());
            db.write(writes,batch);
        }catch(RocksDBException e){throw new IllegalStateException("Coverage batch failed",e);}
    }
    public void sync() {
        // RocksDB permits concurrent writers; their guard sync still precedes voxel mutation.
        try{db.flushWal(true);}catch(RocksDBException e){throw new IllegalStateException("Coverage sync failed",e);}
    }
    public record KeyPage(List<byte[]> keys,boolean exhausted){}
    public synchronized KeyPage keys(int kind,byte[] after,int limit) {
        var keys=new ArrayList<byte[]>(limit);
        try(var iterator=db.newIterator()){
            iterator.seek(after==null?new byte[]{(byte)kind}:after);
            if(after!=null&&iterator.isValid()&&Arrays.equals(iterator.key(),after))iterator.next();
            while(iterator.isValid()&&iterator.key()[0]==kind&&keys.size()<limit){keys.add(iterator.key());iterator.next();}
            iterator.status();return new KeyPage(keys,!iterator.isValid()||iterator.key()[0]!=kind);
        }catch(RocksDBException e){throw new IllegalStateException("Coverage scan failed",e);}
    }
    public synchronized void close() {
        try (var cache = this.cache; var options = this.options; var writes = this.writes) {
            try {
                sync();
            } catch (RuntimeException | Error failure) {
                try {
                    db.closeE();
                } catch (RocksDBException | RuntimeException | Error e) {
                    if (e != failure) failure.addSuppressed(e);
                }
                throw failure;
            }
            db.closeE();
        } catch (RocksDBException e) {
            throw new IllegalStateException("Coverage close failed", e);
        }
    }
}
