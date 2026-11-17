package dev.farfield.lod.ids;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.rocksdb.*;

/**
 * Persistent L0 ID sections ({@link IdNode} compact form plus the section's 64 noise biome IDs), in a
 * database of its own beside the world database so that turning it off leaves that database untouched.
 * <p>
 * Records: {@code n}+node key → node and noise; {@code p}+state ID → state name, {@code b}+biome ID → biome name (the
 * session palette, appended as IDs first reach the store). Sections are cached decoded up to a byte budget (second-chance
 * FIFO eviction) and otherwise loaded on demand. One writer; reads come from any number of bake workers and take no
 * store lock: the cache, the negative cache and the counters are concurrent.
 */
public final class IdSectionStore implements AutoCloseable {
    public static final String DIRECTORY="id-sections-v1";
    /** A section to store: its cells ({@code state << 8 | light}) and noise biome IDs (64, quart x + z*4 + y*16). */
    public record Put(LodNodeKey key,int[] cells,int[] noise){}
    /** A pre-encoded section ready to write to RocksDB and insert into IdWorld without re-converting cells. */
    public record PreparedPut(LodNodeKey key,IdNode node,int[] cells,int[] noise,byte[] value,long encodeNanos,
                              int stateMask,boolean lightSame,int firstLight){}
    /** A stored section. */
    public record Stored(IdNode node,int[] noise){long bytes(){return node.bytes()+16L+noise.length*4L;}}

    private final RocksDB db;private final Options options;private final WriteOptions writes;private final ReadOptions reads;
    private final LRUCache blockCache;
    private final IdPalette palette;
    private final long cacheBudget;
    /** A cached section and its second-chance bit (set by every hit). */
    private static final class Entry{final Stored stored;volatile boolean referenced;Entry(Stored stored){this.stored=stored;}}
    private final java.util.concurrent.ConcurrentHashMap<LodNodeKey,Entry> cache=new java.util.concurrent.ConcurrentHashMap<>(1<<16);
    private final java.util.concurrent.ConcurrentLinkedQueue<LodNodeKey> order=new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.concurrent.atomic.AtomicLong cacheBytes=new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.locks.ReentrantLock evicting=new java.util.concurrent.locks.ReentrantLock();
    private int storedStates,storedBiomes;
    private volatile long generation=1L;
    private static final byte[] GENERATION_KEY=new byte[]{'g'};
    private final java.util.concurrent.atomic.LongAdder puts=new java.util.concurrent.atomic.LongAdder(),putBytes=new java.util.concurrent.atomic.LongAdder(),
            putNanos=new java.util.concurrent.atomic.LongAdder(),encodeNanos=new java.util.concurrent.atomic.LongAdder(),gets=new java.util.concurrent.atomic.LongAdder(),
            cacheHits=new java.util.concurrent.atomic.LongAdder(),loads=new java.util.concurrent.atomic.LongAdder(),loadNanos=new java.util.concurrent.atomic.LongAdder(),
            absent=new java.util.concurrent.atomic.LongAdder(),windows=new java.util.concurrent.atomic.LongAdder(),windowNanos=new java.util.concurrent.atomic.LongAdder(),
            windowMissing=new java.util.concurrent.atomic.LongAdder(),absentHits=new java.util.concurrent.atomic.LongAdder();

    public IdSectionStore(Path directory,IdPalette palette,long cacheBudget)throws IOException{
        this.palette=palette;this.cacheBudget=cacheBudget;
        try{RocksDB.loadLibrary();Files.createDirectories(directory);}catch(LinkageError|RuntimeException failure){throw new IOException("Cannot load RocksDB",failure);}
        blockCache=new LRUCache(16L<<20);
        options=new Options().setCreateIfMissing(true).setWriteBufferSize(8L<<20).setMaxWriteBufferNumber(2).setMaxBackgroundJobs(1)
                .setCompressionType(CompressionType.NO_COMPRESSION)
                .setTableFormatConfig(new BlockBasedTableConfig().setBlockCache(blockCache).setCacheIndexAndFilterBlocks(true).setFilterPolicy(new BloomFilter(10)));
        writes=new WriteOptions();reads=new ReadOptions();
        RocksDB opened=null;
        try{opened=RocksDB.open(options,directory.toString());generation=readGeneration(opened);db=opened;}
        catch(IOException|RocksDBException failure){if(opened!=null)opened.close();writes.close();reads.close();options.close();blockCache.close();throw new IOException("Cannot open ID section store",failure);}
    }

    /**
     * Stores sections (one write batch) and keeps them cached. Encoding runs outside the store lock, so readers never wait
     * for it; the database write and the cache update happen in that order, under the writer's own lock.
     */
    /** Pre-encodes one core section into an immutable payload ready for batched DB writes and ID world insertion. */
    public static PreparedPut prepare(LodNodeKey key,dev.farfield.lod.facts.CoreSectionSource source,IdPalette palette){
        long started=System.nanoTime();
        var prepared=source.toPreparedNode(palette);
        int[] noise=source.compactNoiseBiomeIds(palette);
        byte[] value=encodeValue(prepared.node(),noise);
        return new PreparedPut(key,prepared.node(),prepared.cells(),noise,value,System.nanoTime()-started,
                prepared.stateMask(),prepared.lightSame(),prepared.firstLight());
    }
    private static byte[] encodeValue(IdNode node,int[] noise){
        var value=ByteBuffer.allocate(node.encodedBytes()+1+noise.length*4);
        value.put((byte)noise.length);for(int id:noise)value.putInt(id);node.write(value);
        return value.array();
    }
    /** Stores sections whose ID nodes and serialized payloads were prepared ahead of the store writer thread. */
    public void putPrepared(List<PreparedPut> sections)throws IOException{
        if(sections.isEmpty())return;
        long started=System.nanoTime();
        var keys=new LodNodeKey[sections.size()];
        var nodes=new Stored[sections.size()];
        var values=new byte[sections.size()][];
        long prepEncode=0;
        for(int i=0;i<nodes.length;i++){
            var s=sections.get(i);
            keys[i]=s.key();
            nodes[i]=new Stored(s.node(),s.noise());
            values[i]=s.value();
            prepEncode+=s.encodeNanos();
        }
        writePrepared(keys,nodes,values,prepEncode,started);
    }
    /** Stores multiple changed sections together; each value stores compacted noise IDs followed by its IdNode. */
    public void put(List<Put> sections)throws IOException{
        if(sections.isEmpty())return;
        long started=System.nanoTime();
        var keys=new LodNodeKey[sections.size()];
        var nodes=new Stored[sections.size()];var values=new byte[sections.size()][];
        for(int i=0;i<nodes.length;i++){
            var section=sections.get(i);var node=IdNode.of(section.cells());int[] noise=compact(section.noise());
            keys[i]=section.key();
            nodes[i]=new Stored(node,noise);values[i]=encodeValue(node,noise);
        }
        writePrepared(keys,nodes,values,System.nanoTime()-started,started);
    }
    private void writePrepared(LodNodeKey[] keys,Stored[] nodes,byte[][] values,long encodeElapsed,long started)throws IOException{
        synchronized(writer){
            try(var batch=new WriteBatch()){
                // Palette entries first: a section never refers to an ID the store cannot name.
                int states=palette.states();
                for(;storedStates<states;storedStates++)batch.put(nameKey('p',storedStates),palette.stateName(storedStates).getBytes(StandardCharsets.UTF_8));
                int biomes=palette.biomes();
                for(;storedBiomes<biomes;storedBiomes++)batch.put(nameKey('b',storedBiomes),palette.biomeName(storedBiomes).getBytes(StandardCharsets.UTF_8));
                long bytes=0;for(int i=0;i<nodes.length;i++){batch.put(nodeKey(keys[i]),values[i]);bytes+=values[i].length;}
                life.readLock().lock();
                try{if(closed)throw new IOException("ID section store closed");db.write(writes,batch);}finally{life.readLock().unlock();}
                // Epoch first: a read that started before this write neither caches what it read nor records it absent.
                epoch.incrementAndGet();
                for(int i=0;i<nodes.length;i++){absentKeys.remove(keys[i]);remember(keys[i],nodes[i],true);}
                puts.add(nodes.length);putBytes.add(bytes);encodeNanos.add(encodeElapsed);putNanos.add(System.nanoTime()-started);
            }catch(RocksDBException failure){throw new IOException("Cannot write ID sections",failure);}
        }
    }
    private final Object writer=new Object();
    /** Native handles live until close: reads and writes outside the store lock hold the read side. */
    private final java.util.concurrent.locks.ReentrantReadWriteLock life=new java.util.concurrent.locks.ReentrantReadWriteLock();
    private volatile boolean closed;
    /** Incremented by every put: a read that started before one does not cache what it read. */
    private final java.util.concurrent.atomic.AtomicLong epoch=new java.util.concurrent.atomic.AtomicLong();

    /** Whether a section is stored (cache/negative cache, else a database read without decoding). */
    public boolean contains(LodNodeKey key)throws IOException{
        if(cache.containsKey(key))return true;
        if(absentKeys.contains(key))return false;
        life.readLock().lock();
        try{if(closed)throw new IOException("ID section store closed");return db.get(reads,nodeKey(key))!=null;}
        catch(RocksDBException failure){throw new IOException("Cannot read ID section",failure);}
        finally{life.readLock().unlock();}
    }
    /** A section, from the cache or the database (read outside the store lock); null when never stored. */
    public Stored get(LodNodeKey key)throws IOException{
        gets.increment();var cached=cache.get(key);
        if(cached!=null){cached.referenced=true;cacheHits.increment();return cached.stored;}
        if(absentKeys.contains(key)){absentHits.increment();return null;}
        return load(key);
    }
    /** Reads one section from the database outside the store lock, caching what it found (or its absence) unless a put landed meanwhile. */
    private Stored load(LodNodeKey key)throws IOException{
        long seen=epoch.get();
        long started=System.nanoTime();
        byte[] value;
        life.readLock().lock();
        try{if(closed)throw new IOException("ID section store closed");value=db.get(reads,nodeKey(key));}
        catch(RocksDBException failure){throw new IOException("Cannot read ID section",failure);}
        finally{life.readLock().unlock();}
        Stored stored=null;
        if(value!=null){var in=ByteBuffer.wrap(value);int[] noise=new int[in.get()&255];for(int i=0;i<noise.length;i++)noise[i]=in.getInt();stored=new Stored(IdNode.read(in),noise);}
        loadNanos.add(System.nanoTime()-started);
        var cached=cache.get(key);if(cached!=null)return cached.stored;// a put landed meanwhile: it is newer
        if(stored==null){
            absent.increment();
            if(epoch.get()==seen){
                if(absentKeys.size()>=ABSENT_LIMIT)absentKeys.clear();
                absentKeys.add(key);
                // A put that raced in after the check may have removed the key before this add: undo.
                if(epoch.get()!=seen)absentKeys.remove(key);
            }
            return null;
        }
        loads.increment();
        if(epoch.get()==seen){
            var entry=remember(key,stored,false);
            // Never over a put's entry (putIfAbsent); a put racing in after the check removes this possibly older one.
            if(entry!=null&&epoch.get()!=seen&&cache.remove(key,entry))cacheBytes.addAndGet(-stored.bytes());
        }
        return stored;
    }

    /**
     * The 18³ window around section {@code key} (core plus one cell of each neighbour), cells as {@code state << 8 | light}
     * indexed x + z*18 + y*324 with the core at 1..16; cells of absent neighbours are {@link IdNode#UNKNOWN}. Returns the
     * number of absent sections among the 27.
     */
    public int window(LodNodeKey key,int[] out)throws IOException{
        long started=System.nanoTime();int missing=0;
        var keys=WINDOW_KEYS.get();var found=WINDOW_FOUND.get();
        for(int i=0,dy=-1;dy<=1;dy++)for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++,i++)keys[i]=new LodNodeKey(0,key.x()+dx,key.y()+dy,key.z()+dz);
        for(int i=0;i<27;i++)found[i]=get(keys[i]);
        int[] centre=WINDOW_CENTRE.get();
        for(int i=0,dy=-1;dy<=1;dy++)for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++,i++){
            var stored=found[i];found[i]=null;
            if(stored==null)missing++;
            if(dx==0&&dy==0&&dz==0&&stored!=null){
                // The core: one bulk unpack, then 16-cell rows.
                stored.node().cellsInto(centre);
                for(int y=0;y<16;y++)for(int z=0;z<16;z++)System.arraycopy(centre,z*16+y*256,out,1+(z+1)*18+(y+1)*324,16);
                continue;
            }
            // The neighbour's cells that fall in the window: all 16 along an axis for the centre, else its one boundary layer.
            int x0=dx<0?15:0,x1=dx>0?0:15,y0=dy<0?15:0,y1=dy>0?0:15,z0=dz<0?15:0,z1=dz>0?0:15;
            for(int y=y0;y<=y1;y++)for(int z=z0;z<=z1;z++){
                int wy=y+1+dy*16,wz=z+1+dz*16,row=wz*18+wy*324;
                if(stored==null){for(int x=x0;x<=x1;x++)out[row+x+1+dx*16]=IdNode.UNKNOWN;continue;}
                var node=stored.node();int base=z*16+y*256;
                for(int x=x0;x<=x1;x++)out[row+x+1+dx*16]=node.cell(base+x);
            }
        }
        windows.increment();windowMissing.add(missing);windowNanos.add(System.nanoTime()-started);
        return missing;
    }
    private static final ThreadLocal<LodNodeKey[]> WINDOW_KEYS=ThreadLocal.withInitial(()->new LodNodeKey[27]);
    private static final ThreadLocal<Stored[]> WINDOW_FOUND=ThreadLocal.withInitial(()->new Stored[27]);
    private static final ThreadLocal<int[]> WINDOW_CENTRE=ThreadLocal.withInitial(()->new int[IdNode.CELLS]);
    /** Keys a read found absent since the last put of each (a negative cache; bounded, cleared when full). */
    private final java.util.Set<LodNodeKey> absentKeys=java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final int ABSENT_LIMIT=1<<20;

    /** Monotonic store generation, below {@code 1L << 62}, incremented when palette mismatch clears the store. */
    public long generation(){return generation;}
    private long readGeneration()throws IOException{
        life.readLock().lock();
        try{if(closed)throw new IOException("ID section store closed");return readGeneration(db);}
        finally{life.readLock().unlock();}
    }
    private long readGeneration(RocksDB handle)throws IOException{
        byte[] raw;
        try{raw=handle.get(reads,GENERATION_KEY);}
        catch(RocksDBException failure){throw new IOException("Cannot read ID section store generation",failure);}
        if(raw==null)return 1L;
        if(raw.length!=8)throw new IOException("Invalid ID section store generation");
        long value=ByteBuffer.wrap(raw).getLong();
        return value>0&&value<(1L<<62)?value:1L;
    }
    private void writeGeneration(long value)throws IOException{
        byte[] bytes=ByteBuffer.allocate(8).putLong(value).array();
        life.readLock().lock();
        try{if(closed)throw new IOException("ID section store closed");db.put(writes,GENERATION_KEY,bytes);}
        catch(RocksDBException failure){throw new IOException("Cannot persist ID section store generation",failure);}
        finally{life.readLock().unlock();}
    }

    /**
     * Binds the stored state and biome names to the session palette, in ID order, so stored sections keep their meaning.
     * Call before the palette assigns anything else. A palette that already names an ID differently (an ID assigned
     * before the store opened) makes the stored sections meaningless: they are deleted and false is returned.
     */
    public synchronized boolean bindPalette()throws IOException{
        long current=readGeneration();
        var states=names('p');var biomes=names('b');boolean consistent=true;
        for(int id=0;id<states.size()&&consistent;id++)consistent=palette.state(states.get(id))==id;
        for(int id=0;id<biomes.size()&&consistent;id++)consistent=palette.biome(biomes.get(id))==id;
        if(consistent){storedStates=states.size();storedBiomes=biomes.size();generation=current;writeGeneration(current);return true;}
        try{db.deleteRange(new byte[]{0},new byte[]{(byte)0xff});}catch(RocksDBException failure){throw new IOException("Cannot clear ID section store",failure);}
        long next=current+1L>=(1L<<62)?1L:current+1L;
        writeGeneration(next);generation=next;
        clearCache();storedStates=0;storedBiomes=0;resets++;
        return false;
    }
    private java.util.List<String> names(char kind){
        var out=new java.util.ArrayList<String>();
        try(var iterator=db.newIterator(reads)){
            for(iterator.seek(nameKey(kind,0));iterator.isValid();iterator.next()){
                byte[] key=iterator.key();if(key.length!=5||key[0]!=kind)break;
                if(ByteBuffer.wrap(key,1,4).getInt()!=out.size())break;// a gap: names after it are unusable
                out.add(new String(iterator.value(),StandardCharsets.UTF_8));
            }
        }
        return out;
    }
    private long resets;
    /** Every stored section key (benches and tools). */
    public synchronized java.util.List<LodNodeKey> keys(){
        var out=new java.util.ArrayList<LodNodeKey>();
        try(var iterator=db.newIterator(reads)){
            for(iterator.seek(new byte[]{'n'});iterator.isValid();iterator.next()){
                byte[] key=iterator.key();if(key.length!=13||key[0]!='n')break;
                var in=ByteBuffer.wrap(key,1,12);int x=in.getInt()^Integer.MIN_VALUE,z=in.getInt()^Integer.MIN_VALUE,y=in.getInt()^Integer.MIN_VALUE;
                out.add(new LodNodeKey(0,x,y,z));
            }
        }
        return out;
    }
    /** Visits every persisted L0 section key sequentially without value decoding or building a key list. */
    public void forEachKey(java.util.function.Consumer<LodNodeKey> consumer)throws IOException{
        life.readLock().lock();
        try{
            if(closed)throw new IOException("ID section store closed");
            try(var iterator=db.newIterator(reads)){
                for(iterator.seek(new byte[]{'n'});iterator.isValid();iterator.next()){
                    byte[] key=iterator.key();if(key.length!=13||key[0]!='n')break;
                    var in=ByteBuffer.wrap(key,1,12);int x=in.getInt()^Integer.MIN_VALUE,z=in.getInt()^Integer.MIN_VALUE,y=in.getInt()^Integer.MIN_VALUE;
                    consumer.accept(new LodNodeKey(0,x,y,z));
                }
            }
        }finally{life.readLock().unlock();}
    }
    /** Drops every cached section (benches: cold reads). */
    public void clearCache(){evicting.lock();try{cache.clear();order.clear();cacheBytes.set(0);absentKeys.clear();}finally{evicting.unlock();}}
    /**
     * Caches a section: replacing ({@code replace}, a put) or only when absent (a load; null when another entry won).
     * Returns the entry it inserted.
     */
    private Entry remember(LodNodeKey key,Stored stored,boolean replace){
        var entry=new Entry(stored);
        Entry old;
        if(replace)old=cache.put(key,entry);
        else{old=cache.putIfAbsent(key,entry);if(old!=null)return null;}
        cacheBytes.addAndGet(stored.bytes()-(old==null?0:old.stored.bytes()));
        if(old==null)order.add(key);
        if(cacheBytes.get()>cacheBudget)evict();
        return entry;
    }
    /** Second-chance FIFO: one thread at a time; a referenced entry goes to the back once. */
    private void evict(){
        if(!evicting.tryLock())return;
        try{
            int spins=0;
            while(cacheBytes.get()>cacheBudget&&spins++<1<<20){
                var key=order.poll();if(key==null)break;
                var entry=cache.get(key);if(entry==null)continue;
                if(entry.referenced){entry.referenced=false;order.add(key);continue;}
                if(cache.remove(key,entry))cacheBytes.addAndGet(-entry.stored.bytes());
            }
        }finally{evicting.unlock();}
    }
    private static int[] compact(int[] noise){for(int i=1;i<noise.length;i++)if(noise[i]!=noise[0])return noise;return new int[]{noise[0]};}
    private static byte[] nodeKey(LodNodeKey key){
        return ByteBuffer.allocate(13).put((byte)'n').putInt(key.x()^Integer.MIN_VALUE).putInt(key.z()^Integer.MIN_VALUE).putInt(key.y()^Integer.MIN_VALUE).array();
    }
    private static byte[] nameKey(char kind,int id){return ByteBuffer.allocate(5).put((byte)kind).putInt(id).array();}

    public synchronized Map<String,Long> stats(){
        var out=new LinkedHashMap<String,Long>();
        out.put("idStorePuts",puts.sum());out.put("idStorePutBytes",putBytes.sum());out.put("idStorePutNanos",putNanos.sum());out.put("idStoreEncodeNanos",encodeNanos.sum());
        out.put("idStoreGets",gets.sum());out.put("idStoreCacheHits",cacheHits.sum());out.put("idStoreLoads",loads.sum());out.put("idStoreLoadNanos",loadNanos.sum());out.put("idStoreAbsent",absent.sum());
        out.put("idStoreWindows",windows.sum());out.put("idStoreWindowNanos",windowNanos.sum());out.put("idStoreWindowMissing",windowMissing.sum());
        out.put("idStoreResets",resets);out.put("idStoreAbsentHits",absentHits.sum());out.put("idStoreAbsentKeys",(long)absentKeys.size());out.put("idStoreCacheSections",(long)cache.size());out.put("idStoreCacheBytes",cacheBytes.get());
        if(!closed)try{out.put("idStoreMemtableBytes",Long.parseLong(db.getProperty("rocksdb.cur-size-all-mem-tables")));
            out.put("idStoreBlockCacheBytes",blockCache.getUsage());}catch(RocksDBException|NumberFormatException ignored){}
        return out;
    }
    @Override public void close(){
        life.writeLock().lock();
        try{if(closed)return;closed=true;synchronized(this){db.close();writes.close();reads.close();options.close();blockCache.close();}}
        finally{life.writeLock().unlock();}
    }
}
