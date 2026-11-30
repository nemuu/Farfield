package dev.farfield.lod.storage;

import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.diagnostics.PerformanceMetrics;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import org.rocksdb.*;

/** One generation, one native database. The caller serializes writes and owns its lifetime. */
public final class WorldDatabase implements AutoCloseable {
    static { dev.farfield.PipelineOptions.apply(); }
    /** farfield.idSource opens its own namespace: its facts carry no core payloads. */
    public static final String NAMESPACE=dev.farfield.lod.ids.IdSource.ENABLED?"world-db-v2-ids":"world-db-v2";
    public enum Family { META, MAPPINGS, FACTS, DERIVED }
    public record KeyPage(List<byte[]> keys,byte[] nextAfter,boolean complete) {}
    private static final byte[] SCHEMA="schema".getBytes(StandardCharsets.US_ASCII);
    private final Path directory;
    private final RocksDB db;
    private final DBOptions options;
    private final LRUCache cache;
    private final BloomFilter filter;
    private final ReadOptions reads;
    private final List<ColumnFamilyOptions> familyOptions=new ArrayList<>();
    private final List<ColumnFamilyHandle> handles=new ArrayList<>();
    private final Set<Batch> batches=Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean closed;
    private volatile IOException writeFailure;
    private long commits,syncCommits,readCount,mappingVersion,overlayHits;
    private int schemaVersion;
    private final boolean memoryDiagnostics=Boolean.getBoolean("farfield.memoryDiagnostics");
    private long memorySampleNanos=Long.MIN_VALUE;
    private Map<String,Long> nativeMemory=Map.of();
    private final MetadataReadCache metadataReads=new MetadataReadCache(4L*1024*1024);
    /**
     * farfield.writeBehind (default on; false restores synchronous writes): a commit becomes visible in an in-memory overlay at once and a single writer
     * thread applies the batches to RocksDB in commit order.
     */
    static final boolean WRITE_BEHIND=!"false".equalsIgnoreCase(System.getProperty("farfield.writeBehind"));
    private static final boolean FAST_META=dev.farfield.PipelineOptions.enabledByDefault("farfield.dbFastMeta");
    private static final long WRITE_BEHIND_BYTES=Math.max(16L,Long.getLong("farfield.writeBehindMiB",256L))*1024*1024;
    static int defaultMaxOpenFiles(boolean directL0){return directL0?128:-1;}
    static long defaultBlockCacheMiB(boolean directL0){return directL0?24L:128L;}
    static long defaultWriteBufferBytes(boolean directL0){return directL0?(2L*1024*1024):(4L*1024*1024);}
    /**
     * farfield.dbMaxOpenFiles (read per open): RocksDB table-reader handles kept open (-1 keeps every SST open).
     * Under DIRECT_L0, WorldDatabase no longer serves heavy hot reads so 128 handles bounds native table-reader memory.
     */
    static int maxOpenFiles(){return Integer.getInteger("farfield.dbMaxOpenFiles",defaultMaxOpenFiles(dev.farfield.lod.ids.IdSource.DIRECT_L0));}
    /**
     * farfield.dbBlockCacheMiB (read per open): shared block cache for data, index and filter blocks. Under DIRECT_L0
     * this defaults to 24 MiB since section/geometry payloads live in IdSectionStore / GeometryPageStore.
     */
    static long blockCacheBytes(){return Math.max(8,Integer.getInteger("farfield.dbBlockCacheMiB",(int)defaultBlockCacheMiB(dev.farfield.lod.ids.IdSource.DIRECT_L0)))*1024L*1024;}
    /** farfield.metadataPrefetch (default on): window scans warm their per-key metadata with one sorted MultiGet. */
    /** Read once: a property lookup on every metadata get was ~2% of the storage owner. */
    private static final boolean METADATA_CACHE_DISABLED=Boolean.getBoolean("farfield.disableMetadataCache");
    public static final boolean METADATA_PREFETCH=!"false".equalsIgnoreCase(System.getProperty("farfield.metadataPrefetch"));
    /** Newest value not yet written to RocksDB; a null value marks a deletion. */
    private record Pending(byte[] value,long sequence) {}
    /** One map per family in RocksDB's default order, unsigned bytes. */
    private final List<java.util.concurrent.ConcurrentSkipListMap<byte[],Pending>> overlay;
    private final Writer writer;
    public long mappingVersion(){return mappingVersion;}

    public WorldDatabase(Path generationRoot)throws IOException {this(generationRoot,WRITE_BEHIND);}
    public WorldDatabase(Path generationRoot,boolean writeBehind)throws IOException {this(generationRoot,NAMESPACE,true,writeBehind);}
    /** Only for explicit exports into an empty destination; never opens the active v2 database. */
    public static WorldDatabase legacyExport(Path generationRoot)throws IOException{return new WorldDatabase(generationRoot,"world-db-v1",false,false);}
    private WorldDatabase(Path generationRoot,String namespace,boolean upgrade,boolean writeBehind)throws IOException {
        directory=prepare(generationRoot,namespace,upgrade);
        safeDirectories(directory);
        try(var entries=Files.newDirectoryStream(directory)){
            for(Path entry:entries){var attrs=Files.readAttributes(entry,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                if(!attrs.isRegularFile())throw new IOException("Unexpected linked/non-file database entry: "+entry);}
        }
        try{RocksDB.loadLibrary();}catch(LinkageError|RuntimeException failure){throw new IOException("Cannot load RocksDB native library",failure);}
        // This database has one serial owner. Default sharding divides this small cache
        // into isolated budgets that repeatedly evict large SST index/filter blocks.
        // Share the whole cache without changing record validation.
        // farfield.dbHighPriRatio (read per open): the share of the cache kept for index and filter blocks, which RocksDB
        // inserts with high priority. Without a pool they competed with data blocks; 0.5 drew a join without a working
        // set ~15% faster over its first 10 s. (HyperClockCache measured no better.)
        cache=new LRUCache(blockCacheBytes(),0,false,Double.parseDouble(System.getProperty("farfield.dbHighPriRatio","0.5")));
        filter=new BloomFilter(10);
        options=new DBOptions().setCreateIfMissing(true).setCreateMissingColumnFamilies(true)
                .setParanoidChecks(true).setWalRecoveryMode(WALRecoveryMode.TolerateCorruptedTailRecords)
                // With only 64 file handles, the default 64 table-cache shards can
                // evict colliding hot SST readers on every metadata lookup. This
                // database has one I/O owner; share the same bounded table capacity.
                .setMaxBackgroundJobs(2).setMaxOpenFiles(maxOpenFiles()).setTableCacheNumshardbits(0).setMaxTotalWalSize(64L*1024*1024);
        reads=new ReadOptions().setVerifyChecksums(true);
        RocksDB opened=null;
        try{
            var descriptors=new ArrayList<ColumnFamilyDescriptor>();
            long writeBufferBytes=defaultWriteBufferBytes("world-db-v2-ids".equals(namespace));
            for(Family family:Family.values()){
                var cf=new ColumnFamilyOptions().setWriteBufferSize(writeBufferBytes).setMaxWriteBufferNumber(2)
                        .setCompressionType(family==Family.FACTS||family==Family.DERIVED||(FAST_META&&family==Family.META)?CompressionType.NO_COMPRESSION:CompressionType.ZSTD_COMPRESSION)
                        .setTableFormatConfig(new BlockBasedTableConfig().setBlockCache(cache).setCacheIndexAndFilterBlocks(true).setFilterPolicy(filter));
                familyOptions.add(cf);
                descriptors.add(new ColumnFamilyDescriptor(family==Family.META?RocksDB.DEFAULT_COLUMN_FAMILY:
                        family.name().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII),cf));
            }
            opened=RocksDB.open(options,directory.toString(),descriptors,handles);
            byte[] schema=opened.get(handles.get(0),reads,SCHEMA);
            int expected=upgrade?3:1;
            if(schema!=null&&(schema.length!=4||ByteBuffer.wrap(schema).getInt()<1||ByteBuffer.wrap(schema).getInt()>expected))throw new IOException("Unsupported world database schema");
            schemaVersion=schema==null?(upgrade?2:1):Math.max(ByteBuffer.wrap(schema).getInt(),upgrade?2:1);
            if(schema==null||ByteBuffer.wrap(schema).getInt()!=schemaVersion){try(var write=new WriteOptions().setSync(true)){opened.put(handles.get(0),write,SCHEMA,ByteBuffer.allocate(4).putInt(schemaVersion).array());}}
            db=opened;
        }catch(RocksDBException|IOException|RuntimeException failure){
            handles.forEach(ColumnFamilyHandle::close);if(opened!=null)opened.close();
            familyOptions.forEach(ColumnFamilyOptions::close);reads.close();options.close();filter.close();cache.close();
            throw failure instanceof IOException io?io:new IOException("Cannot open world database",failure);
        }
        if(writeBehind){
            var maps=new ArrayList<java.util.concurrent.ConcurrentSkipListMap<byte[],Pending>>();
            for(int i=0;i<Family.values().length;i++)maps.add(new java.util.concurrent.ConcurrentSkipListMap<>(Arrays::compareUnsigned));
            overlay=List.copyOf(maps);writer=new Writer();
        }else{overlay=null;writer=null;}
    }

    private static Path prepare(Path generationRoot,String namespace,boolean upgrade)throws IOException{
        Path root=generationRoot.toAbsolutePath().normalize();safeDirectories(root);Path target=root.resolve(namespace);
        if(upgrade&&namespace.equals("world-db-v2")&&!Files.exists(target,LinkOption.NOFOLLOW_LINKS)&&Files.exists(root.resolve("world-db-v1"),LinkOption.NOFOLLOW_LINKS)){
            Path staged=root.resolve("w2t-"+UUID.randomUUID().toString().substring(0,8));
            // A RocksDB checkpoint preserves the old database and atomically captures all column families.
            try(var legacy=new WorldDatabase(root,"world-db-v1",false,false);var checkpoint=Checkpoint.create(legacy.db)){
                checkpoint.createCheckpoint(staged.toString());
                Files.writeString(root.resolve("facts-v2-migration.protected"),"Legacy checkpoint retained. Export/verify v2 before rollback or cleanup.\n",StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING);
                Files.move(staged,target,StandardCopyOption.ATOMIC_MOVE);
            }catch(RocksDBException error){throw new IOException("Cannot checkpoint legacy facts; original database preserved",error);}
        }
        return target;
    }


    public Path directory(){return directory;}
    public boolean coreRecordsEnabled(){return schemaVersion>=3;}
    /** One recoverable checkpoint before introducing records that older clients cannot decode. */
    public void enableCoreRecords()throws IOException{
        ensureOpen();if(coreRecordsEnabled())return;
        if(schemaVersion!=2)throw new IOException("Core sources require the current database namespace");
        if(scanKeys(Family.FACTS,new byte[0],null,1).keys().isEmpty()){
            try(var batch=newBatch()){batch.put(Family.META,SCHEMA,ByteBuffer.allocate(4).putInt(3).array()).commitDurable();}
            schemaVersion=3;return; // A new database has no previous source contents to preserve.
        }
        Path backup=directory.resolveSibling("world-db-v2-before-core");
        Path marker=directory.getParent().resolve("facts-core-migration.protected");
        if(Files.exists(backup,LinkOption.NOFOLLOW_LINKS)){
            if(!Files.isDirectory(backup,LinkOption.NOFOLLOW_LINKS)||Files.isSymbolicLink(backup)
                    ||!Files.isRegularFile(backup.resolve("CURRENT"),LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Invalid pre-core checkpoint; original preserved");
        }else{
            Path staged=directory.resolveSibling("core-checkpoint-"+UUID.randomUUID());
            drain();
            try(var checkpoint=Checkpoint.create(db)){
                checkpoint.createCheckpoint(staged.toString());Files.move(staged,backup,StandardCopyOption.ATOMIC_MOVE);
            }catch(RocksDBException error){throw new IOException("Cannot preserve pre-core checkpoint",error);}
        }
        Files.writeString(marker,"Pre-core source checkpoint retained at world-db-v2-before-core. Older clients cannot read schema 3.\n",
                StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING);
        try(var batch=newBatch()){batch.put(Family.META,SCHEMA,ByteBuffer.allocate(4).putInt(3).array()).commitDurable();}
        schemaVersion=3;
    }
    public byte[] get(Family family,byte[] key)throws IOException{
        ensureOpen();Objects.requireNonNull(key);
        if(overlay!=null){var pending=overlay.get(family.ordinal()).get(key);if(pending!=null){overlayHits++;return pending.value()==null?null:pending.value().clone();}}
        boolean cache=family==Family.META&&key.length<=256&&!METADATA_CACHE_DISABLED;
        if(cache){var value=metadataReads.get(key);if(value!=null)return value.data();}
        try{readCount++;var value=db.get(handle(family),reads,key);if(cache)metadataReads.put(key,value);return value;}
        catch(RocksDBException failure){throw new IOException("Cannot read "+family,failure);}
    }
    /**
     * As {@link #get} for a caller that only reads the value: {@code reader} sees the stored bytes (null when absent)
     * without the defensive copy, and must neither keep nor modify them.
     */
    public long peek(Family family,byte[] key,java.util.function.ToLongFunction<byte[]> reader)throws IOException{
        ensureOpen();Objects.requireNonNull(key);
        if(overlay!=null){var pending=overlay.get(family.ordinal()).get(key);if(pending!=null){overlayHits++;return reader.applyAsLong(pending.value());}}
        boolean cache=family==Family.META&&key.length<=256&&!METADATA_CACHE_DISABLED;
        if(cache){var value=metadataReads.peek(key);if(value!=null)return reader.applyAsLong(value.data());}
        byte[] value;
        try{readCount++;value=db.get(handle(family),reads,key);}
        catch(RocksDBException failure){throw new IOException("Cannot read "+family,failure);}
        if(cache)metadataReads.put(key,value);
        return reader.applyAsLong(value);
    }
    /**
     * Loads absent META cache entries with one native MultiGet, so the point reads that follow hit the read cache.
     * Keys the overlay holds stay uncached, exactly as get() leaves them.
     */
    public void prefetchMetadata(List<byte[]> keys)throws IOException{
        ensureOpen();
        if(METADATA_CACHE_DISABLED)return;
        var misses=new ArrayList<byte[]>(keys.size());
        var overlayMeta=overlay==null?null:overlay.get(Family.META.ordinal());
        for(byte[] key:keys){
            if(key.length>256||overlayMeta!=null&&overlayMeta.containsKey(key)||metadataReads.get(key)!=null)continue;
            misses.add(key);
        }
        if(misses.isEmpty())return;
        try{
            var values=db.multiGetAsList(reads,Collections.nCopies(misses.size(),handle(Family.META)),misses);
            readCount+=misses.size();
            for(int i=0;i<misses.size();i++)metadataReads.put(misses.get(i),values.get(i));
        }catch(RocksDBException failure){throw new IOException("Cannot read "+Family.META,failure);}
    }
    /** Batch point read preserving input order while respecting the uncommitted write-behind overlay. */
    public List<byte[]> multiGet(Family family,List<byte[]> keys)throws IOException{
        ensureOpen();
        if(keys.isEmpty())return List.of();
        var results=new ArrayList<byte[]>(keys.size());
        var familyOverlay=overlay==null?null:overlay.get(family.ordinal());
        boolean cache=family==Family.META&&!METADATA_CACHE_DISABLED;
        var misses=new ArrayList<byte[]>(keys.size());
        var missIndices=new ArrayList<Integer>(keys.size());
        for(int i=0;i<keys.size();i++){
            byte[] key=Objects.requireNonNull(keys.get(i));
            if(familyOverlay!=null){
                var pending=familyOverlay.get(key);
                if(pending!=null){overlayHits++;results.add(pending.value()==null?null:pending.value().clone());continue;}
            }
            if(cache&&key.length<=256){
                var cached=metadataReads.get(key);
                if(cached!=null){results.add(cached.data());continue;}
            }
            results.add(null);misses.add(key);missIndices.add(i);
        }
        if(!misses.isEmpty()){
            try{
                var values=db.multiGetAsList(reads,Collections.nCopies(misses.size(),handle(family)),misses);
                readCount+=misses.size();
                for(int i=0;i<misses.size();i++){
                    byte[] value=values.get(i);
                    if(cache&&misses.get(i).length<=256)metadataReads.put(misses.get(i),value);
                    results.set(missIndices.get(i),value);
                }
            }catch(RocksDBException failure){throw new IOException("Cannot read "+family,failure);}
        }
        return results;
    }
    public Batch newBatch(){ensureOpen();var batch=new Batch();batches.add(batch);return batch;}
    /**
     * Told of every META key it {@link #watches} once a batch writing it has committed (whatever wrote it), and of
     * {@link #cleared} when a failed commit leaves stored values uncertain. Watched keys are tracked per batch without
     * the metadata cache's 4096-key cap. One watcher; owner thread.
     */
    public interface MetadataWatcher{boolean watches(byte[] key);void changed(byte[] key);void cleared();}
    private volatile MetadataWatcher metadataWatcher;
    public void watchMetadata(MetadataWatcher watcher){metadataWatcher=watcher;}
    public final class Batch implements AutoCloseable {
        private final WriteBatch nativeBatch=new WriteBatch();private boolean done,mappingsChanged,clearMetadata;
        /** Write-behind only: the same changes in order, for the overlay. */
        private final List<Op> ops=writer==null?null:new ArrayList<>();
        private final List<byte[]> changedMetadata=new ArrayList<>();
        private List<byte[]> watchedChanged;
        private void metadataChange(Family family,byte[] key){
            if(family!=Family.META)return;
            var watcher=metadataWatcher;
            if(watcher!=null&&watcher.watches(key)){if(watchedChanged==null)watchedChanged=new ArrayList<>();watchedChanged.add(key.clone());}
            if(clearMetadata)return;
            if(changedMetadata.size()>=4096){changedMetadata.clear();clearMetadata=true;}
            else if(key.length<=256)changedMetadata.add(key.clone());
        }
        private Batch(){}
        public Batch put(Family family,byte[] key,byte[] value)throws IOException{
            check();if(family==Family.MAPPINGS)mappingsChanged=true;try{nativeBatch.put(handle(family),Objects.requireNonNull(key),Objects.requireNonNull(value));metadataChange(family,key);
                if(ops!=null)ops.add(new Op(family.ordinal(),key.clone(),value.clone()));return this;}
            catch(RocksDBException failure){throw new IOException("Cannot stage "+family,failure);}
        }
        public Batch delete(Family family,byte[] key)throws IOException{
            check();if(family==Family.MAPPINGS)mappingsChanged=true;try{nativeBatch.delete(handle(family),Objects.requireNonNull(key));metadataChange(family,key);
                if(ops!=null)ops.add(new Op(family.ordinal(),key.clone(),null));return this;}
            catch(RocksDBException failure){throw new IOException("Cannot stage deletion",failure);}
        }
        /**
         * sync covers the shared WAL, including earlier asynchronous derived writes. Under write-behind the batch is
         * visible at once and the writer applies it in commit order, syncing the WAL after it when sync is set.
         */
        public void commit(boolean sync)throws IOException{
            check();
            if(writer!=null){commitBehind(sync);return;}
            long started=PerformanceMetrics.start();
            boolean profile=PerformanceMetrics.enabled()&&(commits&15)==0;
            PerfContext perf=null;PerfLevel previous=null;
            if(profile){previous=db.getPerfLevel();db.setPerfLevel(PerfLevel.ENABLE_TIME_EXCEPT_FOR_MUTEX);perf=db.getPerfContext();perf.reset();}
            try(var writes=new WriteOptions().setDisableWAL(false).setSync(sync)){
                db.write(writes,nativeBatch);
                if(clearMetadata)metadataReads.clear();else changedMetadata.forEach(metadataReads::invalidate);
                notifyWatched();
                if(mappingsChanged)mappingVersion++;commits++;if(sync)syncCommits++;
            }catch(RocksDBException failure){
                // An I/O error does not prove the WAL write never happened. Never reuse cached
                // source epochs or mapping IDs after an ambiguous native commit outcome.
                writeFailure=new IOException("Cannot commit world database batch; reopen required before further writes",failure);
                metadataReads.clear();{var watcher=metadataWatcher;if(watcher!=null)watcher.cleared();}
                throw writeFailure;
            }
            finally{
                PerformanceMetrics.end(PerformanceMetrics.Stage.DATABASE_WRITE,started);
                if(perf!=null){
                    PerformanceMetrics.elapsed(PerformanceMetrics.Stage.DATABASE_WAL_SAMPLE,perf.getWriteWalTime());
                    PerformanceMetrics.elapsed(PerformanceMetrics.Stage.DATABASE_MEMTABLE_SAMPLE,perf.getWriteMemtableTime());
                    PerformanceMetrics.elapsed(PerformanceMetrics.Stage.DATABASE_STALL_SAMPLE,perf.getWriteDelayTime());
                    PerformanceMetrics.elapsed(PerformanceMetrics.Stage.DATABASE_WRITER_WAIT_SAMPLE,perf.getWriteThreadWaitNanos());
                    db.setPerfLevel(previous);
                }
                close();
            }
        }
        /** Returns once this batch and every earlier one are written and the WAL is synced. */
        public void commitDurable()throws IOException{commit(true);if(writer!=null)writer.drain();}
        private void commitBehind(boolean sync)throws IOException{
            long started=PerformanceMetrics.start();
            try{
                long sequence=writer.nextSequence(),bytes=0;var applied=new ArrayList<Applied>(ops.size());
                for(var op:ops){
                    var entry=new Pending(op.value(),sequence);overlay.get(op.family()).put(op.key(),entry);applied.add(new Applied(op.family(),op.key(),entry));
                    // The overlay's heap copy plus the native batch copy.
                    bytes+=2L*(op.key().length+(op.value()==null?0:op.value().length))+96;
                }
                if(clearMetadata)metadataReads.clear();else changedMetadata.forEach(metadataReads::invalidate);
                notifyWatched();
                if(mappingsChanged)mappingVersion++;commits++;if(sync)syncCommits++;
                done=true;batches.remove(this);
                writer.enqueue(new Queued(nativeBatch,sequence,sync,applied,bytes));
            }finally{PerformanceMetrics.end(PerformanceMetrics.Stage.DATABASE_WRITE,started);}
        }
        private void notifyWatched(){
            var watcher=metadataWatcher;if(watcher==null||watchedChanged==null)return;
            for(var key:watchedChanged)watcher.changed(key);
        }
        private void check()throws IOException{
            ensureOpen();if(done)throw new IllegalStateException("Database batch is closed");
            if(writeFailure!=null)throw new IOException("World database writes are suspended until reopen",writeFailure);
        }
        @Override public void close(){if(!done){done=true;nativeBatch.close();batches.remove(this);}}
    }
    /** At most limit keys are copied. Each call releases the native iterator before returning. */
    public KeyPage scanKeys(Family family,byte[] prefix,byte[] afterExclusive,int limit)throws IOException{
        ensureOpen();Objects.requireNonNull(prefix);if(limit<1||limit>4096)throw new IllegalArgumentException("Invalid scan budget");
        if(afterExclusive!=null&&!startsWith(afterExclusive,prefix))throw new IllegalArgumentException("Scan cursor outside prefix");
        if(writer!=null)return writer.scan(family,prefix,afterExclusive,limit);
        var keys=new ArrayList<byte[]>(limit);
        try(var iterator=db.newIterator(handle(family),reads)){
            iterator.seek(afterExclusive==null?prefix:afterExclusive);
            if(afterExclusive!=null&&iterator.isValid()&&Arrays.equals(iterator.key(),afterExclusive))iterator.next();
            while(keys.size()<limit&&iterator.isValid()){
                byte[] key=iterator.key();if(!startsWith(key,prefix))break;keys.add(key);iterator.next();
            }
            boolean complete=!iterator.isValid()||!startsWith(iterator.key(),prefix);iterator.status();
            return new KeyPage(List.copyOf(keys),complete?null:keys.getLast().clone(),complete);
        }catch(RocksDBException failure){throw new IOException("Cannot scan "+family,failure);}
    }
    public long nodeStamp(LodNodeKey key)throws IOException{return decodeCounter(get(Family.META,nodeStampKey(key)),"node stamp");}
    public static byte[] nodeStampKey(LodNodeKey key){byte[] node=nodeKey(key),result=new byte[node.length+1];result[0]='s';System.arraycopy(node,0,result,1,node.length);return result;}
    public static byte[] nodeKey(LodNodeKey key){return ByteBuffer.allocate(13).put((byte)key.level()).putInt(key.x()^Integer.MIN_VALUE)
            .putInt(key.y()^Integer.MIN_VALUE).putInt(key.z()^Integer.MIN_VALUE).array();}
    public static LodNodeKey nodeFromKey(byte[] key)throws IOException{
        if(key.length!=13)throw new IOException("Invalid node key length");var data=ByteBuffer.wrap(key);
        try{return new LodNodeKey(Byte.toUnsignedInt(data.get()),data.getInt()^Integer.MIN_VALUE,data.getInt()^Integer.MIN_VALUE,data.getInt()^Integer.MIN_VALUE);}
        catch(IllegalArgumentException invalid){throw new IOException("Invalid node key",invalid);}
    }
    public static long decodeCounter(byte[] data,String label)throws IOException{
        if(data==null)return 0;if(data.length!=8)throw new IOException("Invalid "+label);long value=ByteBuffer.wrap(data).getLong();
        if(value<0)throw new IOException("Negative "+label);return value;
    }
    /** Called on the I/O owner. Native queries are opt-in and never run on the UI/render thread. */
    public Map<String,Long> storageStats(){
        var result=new LinkedHashMap<String,Long>();
        result.put("databaseCommits",commits);result.put("databaseSyncCommits",syncCommits);result.put("databaseReads",readCount);
        if(writer!=null)writer.stats(result);
        result.put("metadataCacheHits",metadataReads.hits());result.put("metadataCacheBytes",metadataReads.bytes());
        if(memoryDiagnostics&&!closed){
            long now=System.nanoTime();
            if(memorySampleNanos==Long.MIN_VALUE||now-memorySampleNanos>=1_000_000_000L){
                var sample=new LinkedHashMap<String,Long>();
                // All families share one cache. Pinned bytes are a subset, not an extra allocation.
                sample.put("databaseBlockCacheBytes",nativeProperty("rocksdb.block-cache-usage",false));
                sample.put("databasePinnedCacheBytes",nativeProperty("rocksdb.block-cache-pinned-usage",false));
                sample.put("databaseMemtableBytes",nativeProperty("rocksdb.cur-size-all-mem-tables",true));
                sample.put("databaseTableReaderBytes",nativeProperty("rocksdb.estimate-table-readers-mem",true));
                sample.put("databaseMemorySampleNanos",now);nativeMemory=Map.copyOf(sample);memorySampleNanos=now;
            }
            result.putAll(nativeMemory);
        }
        return result;
    }
    private long nativeProperty(String name,boolean sumFamilies){
        try{long value=0;for(var handle:handles){value+=db.getLongProperty(handle,name);if(!sumFamilies)break;}return value;}
        catch(RocksDBException|RuntimeException unavailable){return -1;}
    }
    /** Under write-behind, a request for a WAL sync after the batches committed so far; it does not wait. */
    public void flush()throws IOException{
        ensureOpen();if(writer!=null){if(writeFailure!=null)throw writeFailure;writer.requestSync();return;}
        try{db.flushWal(true);}catch(RocksDBException failure){
            writeFailure=new IOException("Cannot sync world database WAL; reopen required before further writes",failure);throw writeFailure;
        }
    }
    /** Waits until every committed batch is written and the WAL is synced. */
    public void drain()throws IOException{ensureOpen();if(writer!=null)writer.drain();}
    private boolean abandoned;
    /** Tests only: stop the writer where it is, as a crash would, then close without draining. */
    void abandonForTest()throws IOException{abandoned=true;if(writer!=null)writer.abandon();close();}
    @Override public void close()throws IOException{
        if(closed)return;IOException failure=null;
        boolean writerAlive=false;
        if(writer!=null){
            if(!abandoned)try{writer.stop();}catch(IOException error){failure=error;}
            writerAlive=writer.isAlive();
        }
        if(writer==null)try{flush();}catch(IOException error){failure=error;}
        if(writerAlive){
            IOException busy=new IOException("World database writer thread is still active after shutdown timeout; leaving native handles unclosed to avoid use-after-free");
            if(failure==null)failure=busy;else failure.addSuppressed(busy);
            throw failure;
        }
        for(var batch:List.copyOf(batches))batch.close();closed=true;metadataReads.clear();
        handles.forEach(ColumnFamilyHandle::close);
        try{db.closeE();}catch(RocksDBException error){if(failure==null)failure=new IOException("Cannot close world database",error);else failure.addSuppressed(error);}
        finally{reads.close();familyOptions.forEach(ColumnFamilyOptions::close);options.close();filter.close();cache.close();}
        if(failure!=null)throw failure;
    }
    private record Op(int family,byte[] key,byte[] value) {}
    private record Applied(int family,byte[] key,Pending entry) {}
    private record Queued(WriteBatch batch,long sequence,boolean sync,List<Applied> applied,long bytes) {}
    /**
     * The single writer. Batches reach RocksDB in commit order; an overlay entry is removed only after its batch is
     * written and only if no later commit replaced it. Scans hold the read side of removals, so a key cannot vanish
     * between the native iterator's snapshot and the overlay walk.
     */
    private final class Writer {
        private final ArrayDeque<Queued> queue=new ArrayDeque<>();
        private final java.util.concurrent.locks.ReentrantReadWriteLock removals=new java.util.concurrent.locks.ReentrantReadWriteLock();
        private final Thread thread;
        private long sequence,bytes,peakBytes,written,writtenBatches,syncs,busyNanos,stallNanos,stalls;
        private boolean inFlight,syncRequested,stopping;
        Writer(){thread=new Thread(this::run,"FarField db writer");thread.setDaemon(true);thread.start();}
        synchronized long nextSequence(){return ++sequence;}
        synchronized void enqueue(Queued queued)throws IOException{
            long waitStarted=0;
            while(writeFailure==null&&bytes+queued.bytes()>WRITE_BEHIND_BYTES&&(inFlight||!queue.isEmpty())){
                if(waitStarted==0){waitStarted=System.nanoTime();stalls++;}
                try{wait();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();break;}
            }
            if(waitStarted!=0)stallNanos+=System.nanoTime()-waitStarted;
            if(writeFailure!=null){queued.batch().close();throw new IOException("World database writes are suspended until reopen",writeFailure);}
            queue.addLast(queued);bytes+=queued.bytes();peakBytes=Math.max(peakBytes,bytes);notifyAll();
        }
        synchronized void requestSync(){syncRequested=true;notifyAll();}
        boolean isAlive(){return thread.isAlive();}
        void abandon(){
            synchronized(this){stopping=true;for(var queued:queue)queued.batch().close();queue.clear();syncRequested=false;notifyAll();}
            try{thread.join(10_000);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
        }
        synchronized void drain()throws IOException{
            syncRequested=true;notifyAll();
            while(writeFailure==null&&(inFlight||!queue.isEmpty()||syncRequested)){
                try{wait();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new java.io.InterruptedIOException("World database drain interrupted");}
            }
            if(writeFailure!=null)throw writeFailure;
        }
        void stop()throws IOException{
            try{drain();}finally{
                synchronized(this){stopping=true;notifyAll();}
                try{
                    thread.join(10_000);
                    if(thread.isAlive()){thread.interrupt();thread.join(5_000);}
                }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
                // A failed writer leaves its queued native batches behind.
                if(!thread.isAlive())synchronized(this){for(var queued:queue)queued.batch().close();queue.clear();}
            }
        }
        private void run(){
            for(;;){
                List<Queued> group;boolean sync;
                synchronized(this){
                    while(queue.isEmpty()&&!syncRequested&&!stopping)try{wait();}catch(InterruptedException interrupted){return;}
                    if(queue.isEmpty()&&!syncRequested)return;
                    group=new ArrayList<>(Math.min(queue.size(),64));
                    while(!queue.isEmpty()&&group.size()<64)group.add(queue.pollFirst());
                    sync=syncRequested;for(var queued:group)sync|=queued.sync();
                    syncRequested=false;inFlight=true;
                }
                long started=System.nanoTime();
                try(var writes=new WriteOptions().setDisableWAL(false).setSync(false)){
                    for(var queued:group)db.write(writes,queued.batch());
                    if(sync)db.flushWal(true);
                }catch(RocksDBException|RuntimeException|Error failure){
                    synchronized(this){
                        writeFailure=new IOException("Cannot commit world database batch; reopen required before further writes",failure);
                        for(var queued:group)queued.batch().close();inFlight=false;notifyAll();
                    }
                    if(failure instanceof Error err)throw err;
                    return;
                }
                removals.writeLock().lock();
                try{for(var queued:group)for(var applied:queued.applied())overlay.get(applied.family()).remove(applied.key(),applied.entry());}
                finally{removals.writeLock().unlock();}
                long freed=0;for(var queued:group){queued.batch().close();freed+=queued.bytes();}
                synchronized(this){
                    bytes-=freed;if(!group.isEmpty()){written=group.getLast().sequence();writtenBatches+=group.size();}if(sync)syncs++;
                    busyNanos+=System.nanoTime()-started;inFlight=false;notifyAll();
                }
            }
        }
        KeyPage scan(Family family,byte[] prefix,byte[] afterExclusive,int limit)throws IOException{
            removals.readLock().lock();
            try(var iterator=db.newIterator(handle(family),reads)){
                var map=overlay.get(family.ordinal());
                var pending=(afterExclusive==null?map.tailMap(prefix,true):map.tailMap(afterExclusive,false)).entrySet().iterator();
                Map.Entry<byte[],Pending> next=advance(pending,prefix);
                iterator.seek(afterExclusive==null?prefix:afterExclusive);
                if(afterExclusive!=null&&iterator.isValid()&&Arrays.equals(iterator.key(),afterExclusive))iterator.next();
                byte[] stored=iterator.isValid()&&startsWith(iterator.key(),prefix)?iterator.key():null;
                var keys=new ArrayList<byte[]>(limit);
                while(keys.size()<limit&&(next!=null||stored!=null)){
                    int order=next==null?1:stored==null?-1:Arrays.compareUnsigned(next.getKey(),stored);
                    if(order<=0){
                        // An overlay entry, a deletion included, supersedes the stored key it equals.
                        if(next.getValue().value()!=null)keys.add(next.getKey().clone());
                        next=advance(pending,prefix);
                    }else keys.add(stored);
                    if(order>=0){iterator.next();stored=iterator.isValid()&&startsWith(iterator.key(),prefix)?iterator.key():null;}
                }
                iterator.status();
                boolean complete=next==null&&stored==null;
                return new KeyPage(List.copyOf(keys),complete||keys.isEmpty()?null:keys.getLast().clone(),complete||keys.isEmpty());
            }catch(RocksDBException failure){throw new IOException("Cannot scan "+family,failure);}
            finally{removals.readLock().unlock();}
        }
        private static Map.Entry<byte[],Pending> advance(Iterator<Map.Entry<byte[],Pending>> pending,byte[] prefix){
            if(!pending.hasNext())return null;var entry=pending.next();return startsWith(entry.getKey(),prefix)?entry:null;
        }
        synchronized void stats(Map<String,Long> result){
            result.put("writeBehindBytes",bytes);result.put("writeBehindPeakBytes",peakBytes);result.put("writeBehindQueued",(long)queue.size());
            result.put("writeBehindLagBatches",sequence-written);result.put("writeBehindWrittenBatches",writtenBatches);result.put("writeBehindSyncs",syncs);
            result.put("writeBehindBusyNanos",busyNanos);result.put("writeBehindStalls",stalls);result.put("writeBehindStallNanos",stallNanos);
            result.put("writeBehindOverlayHits",overlayHits);
        }
    }
    private ColumnFamilyHandle handle(Family family){return handles.get(Objects.requireNonNull(family).ordinal());}
    private void ensureOpen(){if(closed)throw new IllegalStateException("World database is closed");}
    private static boolean startsWith(byte[] key,byte[] prefix){return key.length>=prefix.length&&Arrays.equals(key,0,prefix.length,prefix,0,prefix.length);}
    private static void safeDirectories(Path path)throws IOException{
        Path current=path.getRoot();
        for(Path component:path){current=current.resolve(component);try{
            var attributes=Files.readAttributes(current,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if(!attributes.isDirectory()||attributes.isSymbolicLink()||attributes.isOther())throw new IOException("Linked/invalid world database path: "+current);
        }catch(NoSuchFileException missing){Files.createDirectory(current);}}
    }
}
