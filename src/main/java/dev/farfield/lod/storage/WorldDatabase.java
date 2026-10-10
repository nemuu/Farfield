package dev.farfield.lod.storage;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import org.rocksdb.*;

/** One generation, one native database. The caller serializes writes and owns its lifetime. */
public final class WorldDatabase implements AutoCloseable {
    public static final String NAMESPACE="world-db-v1";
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
    private IOException writeFailure;
    private long commits,syncCommits,readCount;

    public WorldDatabase(Path generationRoot)throws IOException {
        directory=generationRoot.toAbsolutePath().normalize().resolve(NAMESPACE);
        safeDirectories(directory);
        try(var entries=Files.newDirectoryStream(directory)){
            for(Path entry:entries){var attrs=Files.readAttributes(entry,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                if(!attrs.isRegularFile())throw new IOException("Unexpected linked/non-file database entry: "+entry);}
        }
        try{RocksDB.loadLibrary();}catch(LinkageError|RuntimeException failure){throw new IOException("Cannot load RocksDB native library",failure);}
        cache=new LRUCache(32L*1024*1024);
        filter=new BloomFilter(10);
        options=new DBOptions().setCreateIfMissing(true).setCreateMissingColumnFamilies(true)
                .setParanoidChecks(true).setWalRecoveryMode(WALRecoveryMode.TolerateCorruptedTailRecords)
                .setMaxBackgroundJobs(2).setMaxOpenFiles(64).setMaxTotalWalSize(64L*1024*1024);
        reads=new ReadOptions().setVerifyChecksums(true);
        RocksDB opened=null;
        try{
            var descriptors=new ArrayList<ColumnFamilyDescriptor>();
            for(Family family:Family.values()){
                var cf=new ColumnFamilyOptions().setWriteBufferSize(4L*1024*1024).setMaxWriteBufferNumber(2)
                        .setCompressionType(family==Family.FACTS||family==Family.DERIVED?CompressionType.NO_COMPRESSION:CompressionType.ZSTD_COMPRESSION)
                        .setTableFormatConfig(new BlockBasedTableConfig().setBlockCache(cache).setCacheIndexAndFilterBlocks(true).setFilterPolicy(filter));
                familyOptions.add(cf);
                descriptors.add(new ColumnFamilyDescriptor(family==Family.META?RocksDB.DEFAULT_COLUMN_FAMILY:
                        family.name().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII),cf));
            }
            opened=RocksDB.open(options,directory.toString(),descriptors,handles);
            byte[] schema=opened.get(handles.get(0),reads,SCHEMA);
            if(schema==null){try(var write=new WriteOptions().setSync(true)){opened.put(handles.get(0),write,SCHEMA,ByteBuffer.allocate(4).putInt(1).array());}}
            else if(schema.length!=4||ByteBuffer.wrap(schema).getInt()!=1)throw new IOException("Unsupported world database schema");
            db=opened;
        }catch(RocksDBException|IOException|RuntimeException failure){
            handles.forEach(ColumnFamilyHandle::close);if(opened!=null)opened.close();
            familyOptions.forEach(ColumnFamilyOptions::close);reads.close();options.close();filter.close();cache.close();
            throw failure instanceof IOException io?io:new IOException("Cannot open world database",failure);
        }
    }
    public Path directory(){return directory;}
    public byte[] get(Family family,byte[] key)throws IOException{
        ensureOpen();Objects.requireNonNull(key);try{readCount++;return db.get(handle(family),reads,key);}
        catch(RocksDBException failure){throw new IOException("Cannot read "+family,failure);}
    }
    public Batch newBatch(){ensureOpen();var batch=new Batch();batches.add(batch);return batch;}
    public final class Batch implements AutoCloseable {
        private final WriteBatch nativeBatch=new WriteBatch();private boolean done;
        private Batch(){}
        public Batch put(Family family,byte[] key,byte[] value)throws IOException{
            check();try{nativeBatch.put(handle(family),Objects.requireNonNull(key),Objects.requireNonNull(value));return this;}
            catch(RocksDBException failure){throw new IOException("Cannot stage "+family,failure);}
        }
        public Batch delete(Family family,byte[] key)throws IOException{
            check();try{nativeBatch.delete(handle(family),Objects.requireNonNull(key));return this;}
            catch(RocksDBException failure){throw new IOException("Cannot stage deletion",failure);}
        }
        /** sync covers the shared WAL, including earlier asynchronous derived writes. */
        public void commit(boolean sync)throws IOException{
            check();try(var writes=new WriteOptions().setDisableWAL(false).setSync(sync)){
                db.write(writes,nativeBatch);commits++;if(sync)syncCommits++;
            }catch(RocksDBException failure){
                // An I/O error does not prove the WAL write never happened. Never reuse cached
                // source epochs or mapping IDs after an ambiguous native commit outcome.
                writeFailure=new IOException("Cannot commit world database batch; reopen required before further writes",failure);
                throw writeFailure;
            }
            finally{close();}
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
    public Map<String,Long> storageStats(){return Map.of("databaseCommits",commits,"databaseSyncCommits",syncCommits,"databaseReads",readCount);}
    public void flush()throws IOException{
        ensureOpen();try{db.flushWal(true);}catch(RocksDBException failure){
            writeFailure=new IOException("Cannot sync world database WAL; reopen required before further writes",failure);throw writeFailure;
        }
    }
    @Override public void close()throws IOException{
        if(closed)return;IOException failure=null;
        try{flush();}catch(IOException error){failure=error;}
        for(var batch:List.copyOf(batches))batch.close();closed=true;
        handles.forEach(ColumnFamilyHandle::close);
        try{db.closeE();}catch(RocksDBException error){if(failure==null)failure=new IOException("Cannot close world database",error);else failure.addSuppressed(error);}
        finally{reads.close();familyOptions.forEach(ColumnFamilyOptions::close);options.close();filter.close();cache.close();}
        if(failure!=null)throw failure;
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
