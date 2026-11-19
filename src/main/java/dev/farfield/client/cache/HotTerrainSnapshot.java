package dev.farfield.client.cache;

import dev.farfield.client.render.PersistentKeySet;
import dev.farfield.client.render.RenderTile;
import dev.farfield.client.render.PackedGeometry;
import dev.farfield.lod.QuadMesh;
import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.selection.StreamingWindow;
import java.io.BufferedOutputStream;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.CRC32C;
import java.util.zip.CheckedOutputStream;
import java.util.zip.CheckedInputStream;

/** Bounded completed geometry with per-node provenance and compact CPU source records. */
public final class HotTerrainSnapshot {
    // VERSION 11: meshes no longer keep fluid walls on tile sides and floors (farfield.fluidSeams default on).
    // VERSION 12: level 1-2 meshes leave out coarse surface patches; farfield.coarsePatches keeps them and the v11 file.
    private static final int MAGIC = 0x46464853, VERSION = dev.farfield.lod.TileMesher.COARSE_PATCHES ? 11 : 12;
    private static final int MATERIAL_MAGIC = 0x46464d53, MATERIAL_VERSION = 1;
    private static final int RECENT_MAGIC = 0x46465248, RECENT_VERSION = 1;
    private static final long MAX_FILE_BYTES = 256L * 1024 * 1024;
    // File validation/working-set bound, independent of live CPU residency and discovery hints.
    private static final int MAX_NODES = 262144, MAX_MATERIALS = 65_536, MAX_STRING_BYTES = 4096;
    private static final long WRITE_BYTES = 192L * 1024 * 1024;
    private static final int MAX_PARTS = 65_536, MAX_PART_BYTES = 1024 * 1024;
    private static final String FILE = "hot-terrain-v" + VERSION + ".bin";
    private static final String MATERIAL_FILE = "hot-materials-v1.bin";
    private static final String RECENT_FILE = "recent-hot-terrain-v1.bin";

    public record Recent(Path bakedDirectory,long sourceRevision,long derivedRevision,StreamingWindow window) {}

    public record Data(StreamingWindow window, Set<LodNodeKey> known, Map<LodNodeKey,RenderTile> tiles,
                       Map<LodNodeKey,PackedGeometry> packed,boolean indexComplete) {
        public Data(StreamingWindow window, Set<LodNodeKey> known, Map<LodNodeKey,RenderTile> tiles) {
            this(window,known,tiles,Map.of(),true);
        }
        public Data(StreamingWindow window, Set<LodNodeKey> known, Map<LodNodeKey,RenderTile> tiles,
                    Map<LodNodeKey,PackedGeometry> packed) {
            this(window,known,tiles,packed,true);
        }
        public Data {
            known = PersistentKeySet.copyOf(known);
            tiles = Map.copyOf(tiles);
            packed = Map.copyOf(packed);
            // In-memory input may exceed the file's bounded working-set capacity.
            // File readers validate counts before allocating; bounded() limits writes.
            if (!known.containsAll(tiles.keySet())
                    || !tiles.keySet().containsAll(packed.keySet()))
                throw new IllegalArgumentException("Invalid hot terrain coverage");
        }
    }

    @FunctionalInterface public interface StampLookup { RenderTile.CacheStamp get(LodNodeKey key)throws IOException; }
    public record ReadResult(Data data,String reason,int storedTiles,int staleTiles,int outsideTiles) {}

    /** Run on the database owner. A partial index is never promoted to complete by validating its meshes. */
    public static ReadResult verify(Data data,StreamingWindow expected,StampLookup lookup,boolean trustIndex)throws IOException {
        if(data.window().minY()!=expected.minY()||data.window().height()!=expected.height()||data.window().maxLevel()!=expected.maxLevel())
            throw new IOException("Hot terrain dimension mismatch");
        var tiles=new HashMap<LodNodeKey,RenderTile>();var packed=new HashMap<LodNodeKey,PackedGeometry>();
        int stale=0,outside=0;
        for(var entry:data.tiles().entrySet()) {
            var key=entry.getKey();var tile=entry.getValue();
            if(!expected.includes(key)){outside++;continue;}
            var stored=tile.cacheStamp();
            if(stored==null&&!trustIndex){stale++;continue;}
            var current=lookup.get(key);
            if(current==null||stored!=null&&!stored.equals(current)){stale++;continue;}
            tiles.put(key,stored==null?tile.withCacheStamp(current.source(),current.derived()):tile);
            if(data.packed().containsKey(key))packed.put(key,data.packed().get(key));
        }
        boolean complete=trustIndex&&data.indexComplete()&&data.window().equals(expected)&&stale==0;
        var known=complete?data.known():tiles.keySet();
        String reason=tiles.isEmpty()?"no-valid-nodes":complete?"hit-full-index":"hit-partial-index";
        return new ReadResult(new Data(expected,known,tiles,packed,complete),reason,data.tiles().size(),stale,outside);
    }

    /** Filters an already-verified snapshot to a moved window with compatible vertical bounds. */
    public static Data filterWindow(Data data, StreamingWindow target) {
        if (data == null || target == null) return null;
        if (data.window().minY() != target.minY()
                || data.window().height() != target.height()
                || data.window().maxLevel() != target.maxLevel()) return null;
        if (data.window().equals(target)) return data;
        var known = new HashSet<LodNodeKey>(Math.max(16, data.known().size()));
        for (var key : data.known()) if (target.includes(key)) known.add(key);
        var tiles = new HashMap<LodNodeKey, RenderTile>(Math.max(16, data.tiles().size()));
        for (var entry : data.tiles().entrySet()) if (target.includes(entry.getKey())) tiles.put(entry.getKey(), entry.getValue());
        var packed = new HashMap<LodNodeKey, PackedGeometry>(Math.max(16, data.packed().size()));
        for (var entry : data.packed().entrySet()) if (tiles.containsKey(entry.getKey())) packed.put(entry.getKey(), entry.getValue());
        return new Data(target, known, tiles, packed, false);
    }

    private HotTerrainSnapshot() {}

    /** Retain a bounded startup working set; the full key index still resumes disk streaming. */
    public static Data bounded(Data data) { return bounded(data, WRITE_BYTES); }
    public static Data bounded(Data data,Set<LodNodeKey> recent) { return bounded(data,WRITE_BYTES,recent); }
    /** A snapshot from a larger profile must not bypass the current CPU admission limits. */
    public static Data residentView(Data data,long byteLimit,int solidLimit,int emptyLimit,long generation) {
        var ordered=new TreeSet<LodNodeKey>(data.window().priority());ordered.addAll(data.tiles().keySet());
        var tiles=new HashMap<LodNodeKey,RenderTile>();var packed=new HashMap<LodNodeKey,PackedGeometry>();
        long bytes=0;int solids=0,empties=0;
        for(var key:ordered) {
            var tile=data.tiles().get(key);var geometry=data.packed().get(key);
            if(geometry!=null&&tile.artifact()==null)tile=new RenderTile(key,tile.minY(),tile.mesh(),
                    new dev.farfield.client.render.BuildArtifact(tile.mesh(),geometry,generation,0,0),tile.lodError(),tile.cacheStamp(),tile.knownEmpty());
            boolean empty=tile.mesh().quadCount()==0;
            long cost=dev.farfield.client.render.CpuResidentCost.estimatedBytes(tile);
            if(cost>byteLimit-bytes||empty&&empties>=emptyLimit||!empty&&solids>=solidLimit)continue;
            bytes+=cost;if(empty)empties++;else solids++;
            tiles.put(key,tile);if(geometry!=null)packed.put(key,geometry);
        }
        return new Data(data.window(),data.known(),tiles,packed,data.indexComplete());
    }
    static Data bounded(Data data,long limit) {
        return bounded(data,limit,Set.of());
    }
    static Data bounded(Data data,long limit,Set<LodNodeKey> recent) {
        long bytes=72L+16L*Math.min(MAX_NODES,data.known().size());
        if(bytes>limit)throw new IllegalArgumentException("Hot terrain metadata exceeds budget");
        var tiles=new HashMap<LodNodeKey,RenderTile>();
        var packed=new HashMap<LodNodeKey,PackedGeometry>();
        var ordered=new TreeSet<LodNodeKey>(data.window().priority());ordered.addAll(data.tiles().keySet());
        var costs=new HashMap<LodNodeKey,Long>();
        var geometries=new HashMap<LodNodeKey,PackedGeometry>();
        for(var key:ordered){
            var tile=data.tiles().get(key);var geometry=data.packed().get(key);
            if(geometry==null&&tile.artifact()!=null)geometry=tile.artifact().geometry();
            long cost=160L+(tile.mesh().hasCompactRecords()?tile.mesh().residentSourceBytes():tile.mesh().byteSize());
            for(String material:tile.mesh().materialKeys())cost+=4L+material.getBytes(StandardCharsets.UTF_8).length;
            // A missing packed copy must fit even with one aligned part and one material per quad.
            cost+=geometry==null?163L*tile.mesh().quadCount():geometry.bytes()+28L*geometry.parts().size()+8L*geometry.usedMaterials().size();
            costs.put(key,cost);if(geometry!=null)geometries.put(key,geometry);
        }
        var groups=new java.util.ArrayList<java.util.List<LodNodeKey>>();
        var w=data.window();
        var view=new dev.farfield.lod.selection.HierarchySelector.View(w.x(),w.y(),w.z(),0,w.distanceChunks(),w.maxLevel());
        var cover=new TreeSet<LodNodeKey>(w.priority());
        cover.addAll(dev.farfield.lod.selection.HierarchySelector.coarsestCover(data.tiles().keySet(),view));
        // Certified empty children must survive format-size changes and detail-cache pressure.
        for(var key:ordered)if(data.tiles().get(key).knownEmpty())groups.add(java.util.List.of(key));
        for(var key:cover)groups.add(java.util.List.of(key));
        // Empty proofs are tiny but are required to make an entire child group usable.
        for(var key:ordered)if(data.tiles().get(key).mesh().quadCount()==0)groups.add(java.util.List.of(key));
        var parents=new TreeSet<LodNodeKey>(w.priority());
        for(var key:recent)if(key.level()<w.maxLevel())parents.add(key.parent());
        for(var parent:parents){
            var children=parent.children();
            if(data.tiles().keySet().containsAll(children))groups.add(children);
        }
        // Useful partial groups can still be streamed later, after complete recent groups.
        for(var key:ordered)groups.add(java.util.List.of(key));
        for(var group:groups){
            long cost=0;int added=0;
            for(var key:group)if(!tiles.containsKey(key)){cost+=costs.get(key);added++;}
            if(cost>limit-bytes||added>MAX_NODES-tiles.size())continue;bytes+=cost;
            for(var key:group){
                tiles.put(key,data.tiles().get(key));
                var geometry=geometries.get(key);if(geometry!=null)packed.put(key,geometry);
            }
        }
        Set<LodNodeKey> known=data.known();
        if(known.size()>MAX_NODES){
            // Keep every saved mesh address; fill the remaining hint directory by view priority.
            var hints=new TreeSet<LodNodeKey>(w.priority());hints.addAll(known);
            var kept=new HashSet<LodNodeKey>(tiles.keySet());
            for(var key:hints){if(kept.size()==MAX_NODES)break;kept.add(key);}
            known=kept;
        }
        return new Data(data.window(),known,tiles,packed,data.indexComplete()&&known.size()==data.known().size());
    }

    public static Path path(Path bakedDirectory) { return bakedDirectory.resolve(FILE); }
    private static Path materialPath(Path bakedDirectory) { return bakedDirectory.resolve(MATERIAL_FILE); }

    public static void write(Path bakedDirectory, long sourceRevision, long derivedRevision, Data data) throws IOException {
        write(bakedDirectory,sourceRevision,derivedRevision,data,new dev.farfield.lod.selection.SnapshotBudget(64L*1024*1024));
    }
    public static void write(Path bakedDirectory,long sourceRevision,long derivedRevision,Data data,dev.farfield.lod.selection.SnapshotBudget workBudget)throws IOException {
        if (sourceRevision < 0 || derivedRevision < 0) throw new IllegalArgumentException("Negative terrain revision");
        data=bounded(data);
        Path target = path(bakedDirectory).toAbsolutePath().normalize();
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), ".hot-terrain-", ".tmp");
        try {
            CRC32C crc = new CRC32C();
            try (var raw = Files.newOutputStream(temporary)) {
                var checked = new CheckedOutputStream(raw, crc);
                var buffered = new BufferedOutputStream(checked, 128 * 1024);
                var out = new DataOutputStream(buffered);
                out.writeInt(MAGIC); out.writeInt(VERSION); out.writeLong(sourceRevision); out.writeLong(derivedRevision);
                writeWindow(out, data.window());
                out.writeInt(data.indexComplete()?1:0);
                out.writeInt(data.known().size()); out.writeInt(data.tiles().size());
                for (var key : data.known()) writeKey(out, key);
                for (var entry : data.tiles().entrySet()) {
                    var tile = entry.getValue();
                    if (!entry.getKey().equals(tile.key())) throw new IOException("Hot terrain key mismatch");
                    writeKey(out, entry.getKey()); out.writeInt(tile.minY());out.writeFloat(tile.lodError());out.writeInt(tile.knownEmpty()?1:0);
                    out.writeLong(tile.cacheStamp()==null?-1:tile.cacheStamp().source());
                    out.writeLong(tile.cacheStamp()==null?-1:tile.cacheStamp().derived());
                    var mesh = tile.mesh();
                    try(var lease=dev.farfield.lod.selection.SnapshotLease.tryAcquire(workBudget,mesh.sourceWorkBytes())){
                    if(lease==null)throw new IOException("Hot source expansion deferred by work budget");
                    try(var scope=mesh.openSource(lease)){
                    out.writeInt(mesh.quadCount());
                    var materials = mesh.materialKeys(); out.writeInt(materials.length);
                    for (String material : materials) {
                        byte[] encoded = material.getBytes(StandardCharsets.UTF_8);
                        if (encoded.length > MAX_STRING_BYTES) throw new IOException("Material key exceeds hot cache limit");
                        out.writeInt(encoded.length); out.write(encoded);
                    }
                    if(mesh.hasCompactRecords()){
                        out.writeInt(1);byte[] compact=mesh.compactRecordEncoding();out.writeInt(compact.length);out.write(compact);
                    }else{
                        out.writeInt(0);
                        for(int q=0;q<mesh.quadCount();q++)for(int w=0;w<8;w++)out.writeInt(mesh.encodedWord(q,w));
                        int[] corners=mesh.cornerAttributes();out.writeInt(corners.length);for(int word:corners)out.writeInt(word);
                    }
                    var bounds=mesh.bounds();
                    out.writeFloat(bounds.minX());out.writeFloat(bounds.minY());out.writeFloat(bounds.minZ());
                    out.writeFloat(bounds.maxX());out.writeFloat(bounds.maxY());out.writeFloat(bounds.maxZ());
                    out.writeLong(mesh.contentHash());
                    var packed = data.packed().get(entry.getKey());
                    if (packed == null) packed = PackedGeometry.pack(mesh);
                    if (packed.quads() != mesh.quadCount() || packed.parts().size() > MAX_PARTS)
                        throw new IOException("Invalid packed hot terrain geometry");
                    out.writeInt(packed.parts().size());
                    out.writeInt(packed.texturedQuads());out.writeInt(packed.detailQuads());
                    out.writeInt(packed.cutoutQuads());out.writeInt(packed.translucentQuads());
                    out.writeInt(packed.usedMaterials().size());
                    for (var material : packed.usedMaterials()) {
                        out.writeInt(material.token());out.writeInt(material.layer());
                    }
                    for (var part : packed.parts()) {
                        if (part.bytes() > MAX_PART_BYTES) throw new IOException("Packed hot terrain part exceeds limit");
                        out.writeInt(part.quadCount());out.writeInt(part.bytes());
                        out.writeInt(part.format());
                        out.writeInt(part.layerMask());
                        out.writeFloat(part.centerX());out.writeFloat(part.centerY());out.writeFloat(part.centerZ());
                        out.write(part.data());
                    }
                    }}
                }
                out.flush();
                raw.write(ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
            }
            if (Files.size(temporary) > MAX_FILE_BYTES) throw new IOException("Hot terrain snapshot exceeds byte limit");
            try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            writeMaterials(bakedDirectory,sourceRevision,derivedRevision,data);
            writeRecent(bakedDirectory,sourceRevision,derivedRevision,data.window());
        } finally { Files.deleteIfExists(temporary); }
    }

    private static Path cacheRoot(Path bakedDirectory) {
        Path resource=bakedDirectory.toAbsolutePath().normalize().getParent();
        if(resource==null||!resource.getFileName().toString().startsWith("resources-"))return null;
        Path generation=resource.getParent(),world=generation==null?null:generation.getParent();
        Path worlds=world==null?null:world.getParent();
        return worlds!=null&&worlds.getFileName().toString().equals("worlds-v3")?worlds.getParent():null;
    }

    public static void writeRecent(Path bakedDirectory,long sourceRevision,long derivedRevision,
                                    StreamingWindow window) throws IOException {
        Path root=cacheRoot(bakedDirectory);
        if(root==null)return;
        Path target=root.resolve(RECENT_FILE);
        byte[] relative=root.relativize(bakedDirectory.toAbsolutePath().normalize()).toString()
                .replace('\\','/').getBytes(StandardCharsets.UTF_8);
        if(relative.length>2048)throw new IOException("Hot terrain recent path exceeds limit");
        Path temporary=Files.createTempFile(root,".recent-hot-",".tmp");
        try {
            CRC32C crc=new CRC32C();
            try(var raw=Files.newOutputStream(temporary)) {
                var out=new DataOutputStream(new CheckedOutputStream(raw,crc));
                out.writeInt(RECENT_MAGIC);out.writeInt(RECENT_VERSION);
                out.writeLong(sourceRevision);out.writeLong(derivedRevision);
                writeWindow(out,window);out.writeInt(relative.length);out.write(relative);out.flush();
                raw.write(ByteBuffer.allocate(4).putInt((int)crc.getValue()).array());
            }
            try {Files.move(temporary,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
            catch(AtomicMoveNotSupportedException ignored){Files.move(temporary,target,StandardCopyOption.REPLACE_EXISTING);}
        } finally {Files.deleteIfExists(temporary);}
    }

    public static Recent readRecent(Path cacheRoot,String resourceSignature) throws IOException {
        Path root=cacheRoot.toAbsolutePath().normalize(),source=root.resolve(RECENT_FILE);
        if(!Files.isRegularFile(source))return null;
        long size=Files.size(source);
        if(size<64||size>4096)throw new IOException("Invalid recent hot terrain pointer size");
        byte[] bytes=Files.readAllBytes(source);
        var crc=new CRC32C();crc.update(bytes,0,bytes.length-4);
        if((int)crc.getValue()!=ByteBuffer.wrap(bytes,bytes.length-4,4).getInt())
            throw new IOException("Recent hot terrain pointer checksum mismatch");
        var in=ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        if(in.getInt()!=RECENT_MAGIC||in.getInt()!=RECENT_VERSION)return null;
        long sourceRevision=in.getLong(),derivedRevision=in.getLong();
        StreamingWindow window=readWindow(in);
        int length=checkedCount(in.getInt(),2048);
        if(length>in.remaining())throw new IOException("Truncated recent hot terrain pointer");
        byte[] path=new byte[length];in.get(path);
        if(in.position()!=bytes.length-4)throw new IOException("Recent hot terrain pointer has trailing bytes");
        Path baked=root.resolve(new String(path,StandardCharsets.UTF_8)).normalize();
        if(!baked.startsWith(root)||baked.getParent()==null
                ||!baked.getParent().getFileName().toString().equals("resources-"+resourceSignature))return null;
        return new Recent(baked,sourceRevision,derivedRevision,window);
    }

    /** Small manifest lets model projections start while the large geometry snapshot is still reading. */
    private static void writeMaterials(Path bakedDirectory,long sourceRevision,long derivedRevision,Data data) throws IOException {
        var keys=new TreeSet<String>();
        for(var tile:data.tiles().values())for(String key:tile.mesh().materialKeys())if(!key.isEmpty())keys.add(key);
        if(keys.size()>MAX_MATERIALS)throw new IOException("Too many hot terrain materials");
        Path target=materialPath(bakedDirectory).toAbsolutePath().normalize();
        Path temporary=Files.createTempFile(target.getParent(),".hot-materials-",".tmp");
        try {
            CRC32C crc=new CRC32C();
            try(var raw=Files.newOutputStream(temporary)) {
                var out=new DataOutputStream(new BufferedOutputStream(new CheckedOutputStream(raw,crc),64*1024));
                out.writeInt(MATERIAL_MAGIC);out.writeInt(MATERIAL_VERSION);
                out.writeLong(sourceRevision);out.writeLong(derivedRevision);
                writeWindow(out,data.window());out.writeInt(keys.size());
                for(String key:keys) {
                    byte[] bytes=key.getBytes(StandardCharsets.UTF_8);
                    if(bytes.length>MAX_STRING_BYTES)throw new IOException("Hot material key exceeds limit");
                    out.writeInt(bytes.length);out.write(bytes);
                }
                out.flush();
                raw.write(ByteBuffer.allocate(4).putInt((int)crc.getValue()).array());
            }
            if(Files.size(temporary)>4L*1024*1024)throw new IOException("Hot material manifest exceeds limit");
            try {Files.move(temporary,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
            catch(AtomicMoveNotSupportedException ignored){Files.move(temporary,target,StandardCopyOption.REPLACE_EXISTING);}
            Path global=globalMaterialPath(bakedDirectory);
            if(global!=null) {
                Files.createDirectories(global.getParent());
                Path globalTemporary=Files.createTempFile(global.getParent(),".hot-materials-",".tmp");
                try {
                    Files.copy(target,globalTemporary,StandardCopyOption.REPLACE_EXISTING);
                    try {Files.move(globalTemporary,global,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
                    catch(AtomicMoveNotSupportedException ignored){Files.move(globalTemporary,global,StandardCopyOption.REPLACE_EXISTING);}
                } finally {Files.deleteIfExists(globalTemporary);}
            }
        } finally {Files.deleteIfExists(temporary);}
    }

    private static Path globalMaterialPath(Path bakedDirectory) {
        Path root=cacheRoot(bakedDirectory);
        return root==null?null:root.resolve("materials-v1")
                .resolve(bakedDirectory.getParent().getFileName()+".bin");
    }

    public static Set<String> readGlobalMaterials(Path cacheRoot,String resourceSignature) throws IOException {
        return readMaterialFile(cacheRoot.resolve("materials-v1").resolve("resources-"+resourceSignature+".bin"),
                null,null,null);
    }

    public static Set<String> readMaterials(Path bakedDirectory,long sourceRevision,long derivedRevision,
                                            StreamingWindow expected) throws IOException {
        return readMaterialFile(materialPath(bakedDirectory),sourceRevision,derivedRevision,expected);
    }

    private static Set<String> readMaterialFile(Path source,Long sourceRevision,Long derivedRevision,
                                                StreamingWindow expected) throws IOException {
        if(!Files.isRegularFile(source))return Set.of();
        long size=Files.size(source);
        if(size<64||size>4L*1024*1024)throw new IOException("Invalid hot material manifest size");
        byte[] bytes=Files.readAllBytes(source);
        var crc=new CRC32C();crc.update(bytes,0,bytes.length-4);
        if((int)crc.getValue()!=ByteBuffer.wrap(bytes,bytes.length-4,4).getInt())
            throw new IOException("Hot material manifest checksum mismatch");
        var in=ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        if(in.getInt()!=MATERIAL_MAGIC||in.getInt()!=MATERIAL_VERSION)return Set.of();
        long storedSource=in.getLong(),storedDerived=in.getLong();
        StreamingWindow storedWindow=readWindow(in);
        if(sourceRevision!=null&&(storedSource!=sourceRevision||storedDerived!=derivedRevision
                ||!storedWindow.equals(expected)))return Set.of();
        int count=checkedCount(in.getInt(),MAX_MATERIALS);
        var keys=new java.util.HashSet<String>(count);
        for(int index=0;index<count;index++) {
            int length=checkedCount(in.getInt(),MAX_STRING_BYTES);
            if(length>in.remaining())throw new IOException("Truncated hot material manifest");
            byte[] encoded=new byte[length];in.get(encoded);
            keys.add(new String(encoded,StandardCharsets.UTF_8));
        }
        if(keys.size()!=count||in.position()!=bytes.length-4)throw new IOException("Invalid hot material manifest contents");
        return Set.copyOf(keys);
    }

    /** A mismatch or missing file is a cache miss; malformed bytes are reported to the caller. */
    public static Data read(Path bakedDirectory, long sourceRevision, long derivedRevision, StreamingWindow expected) throws IOException {
        return readDetailed(bakedDirectory,sourceRevision,derivedRevision,expected,null).data();
    }

    /** Without a live database lookup (menu preloading), retain the strict global revision checks. */
    public static ReadResult readDetailed(Path bakedDirectory,long sourceRevision,long derivedRevision,
                                          StreamingWindow expected,StampLookup lookup)throws IOException {
        return readDetailed(bakedDirectory,sourceRevision,derivedRevision,expected,lookup,new dev.farfield.lod.selection.SnapshotBudget(32L*1024*1024));
    }
    public static ReadResult readDetailed(Path bakedDirectory,long sourceRevision,long derivedRevision,
                                          StreamingWindow expected,StampLookup lookup,dev.farfield.lod.selection.SnapshotBudget workBudget)throws IOException {
        Path source = path(bakedDirectory);
        if (!Files.isRegularFile(source)) return new ReadResult(null,"missing-file",0,0,0);
        long size = Files.size(source);
        if (size < 64 || size > MAX_FILE_BYTES) throw new IOException("Invalid hot terrain file size");
        boolean matchingRevisions,matchingWindow;
        try (var header = new DataInputStream(Files.newInputStream(source))) {
            int magic=header.readInt(),version=header.readInt();
            if (magic != MAGIC || version!=VERSION)return new ReadResult(null,"format-mismatch",0,0,0);
            long storedSource=header.readLong(),storedDerived=header.readLong();
            matchingRevisions=storedSource==sourceRevision&&storedDerived==derivedRevision;
            byte[] encodedWindow = header.readNBytes(32);
            if(encodedWindow.length!=32)throw new IOException("Truncated hot terrain window");
            var storedWindow=readWindow(ByteBuffer.wrap(encodedWindow));matchingWindow=storedWindow.equals(expected);
            if(storedWindow.minY()!=expected.minY()||storedWindow.height()!=expected.height()||storedWindow.maxLevel()!=expected.maxLevel())
                return new ReadResult(null,"dimension-mismatch",0,0,0);
            if(lookup==null) {
                if(storedSource!=sourceRevision)return new ReadResult(null,"source-revision-mismatch",0,0,0);
                if(storedDerived!=derivedRevision)return new ReadResult(null,"derived-revision-mismatch",0,0,0);
                if(!matchingWindow)return new ReadResult(null,"window-mismatch",0,0,0);
            }
        }
        // Stream the bounded snapshot without retaining a second file-sized heap array.
        try (var buffer = new SnapshotInput(source,size-4)) {
        if (buffer.getInt() != MAGIC) throw new IOException("Hot terrain changed during read");
        int version=buffer.getInt();if(version!=VERSION)throw new IOException("Hot terrain format changed during read");
        long storedSource=buffer.getLong(),storedDerived=buffer.getLong();
        StreamingWindow window = readWindow(buffer);
        matchingRevisions=storedSource==sourceRevision&&storedDerived==derivedRevision;matchingWindow=window.equals(expected);
        if(window.minY()!=expected.minY()||window.height()!=expected.height()||window.maxLevel()!=expected.maxLevel())
            throw new IOException("Hot terrain dimension changed during read");
        if(lookup==null&&(storedSource!=sourceRevision||storedDerived!=derivedRevision||!window.equals(expected)))
            throw new IOException("Hot terrain identity changed during read");
        boolean completeIndex=checkedCount(buffer.getInt(),1)==1;
        int knownCount = checkedCount(buffer.getInt(), MAX_NODES), tileCount = checkedCount(buffer.getInt(), MAX_NODES);
        var knownMut = new PersistentKeySet.Mutable();
        for (int i = 0; i < knownCount; i++) {
            readKeyInto(buffer, knownMut);
        }
        PersistentKeySet known = knownMut.snapshot();
        if (known.size() != knownCount) throw new IOException("Duplicate hot terrain metadata key");
        var tiles = new HashMap<LodNodeKey,RenderTile>(tileCount);
        var packedTiles = new HashMap<LodNodeKey,PackedGeometry>(tileCount);
        for (int i = 0; i < tileCount; i++) {
            LodNodeKey key = readKey(buffer);
            int minY = buffer.getInt();float error=buffer.getFloat();
            if(!dev.farfield.lod.selection.ContentLod.validError(error))throw new IOException("Invalid hot terrain reduction error");
            boolean knownEmpty=checkedCount(buffer.getInt(),1)==1;
            RenderTile.CacheStamp stamp=null;
            {
                long fact=buffer.getLong(),derived=buffer.getLong();
                if(fact>=0&&derived>=0)stamp=new RenderTile.CacheStamp(fact,derived);
                else if(fact!=-1||derived!=-1)throw new IOException("Invalid hot terrain node stamp");
            }
            int quads = checkedCount(buffer.getInt(), QuadMesh.MAX_QUADS);
            int materialCount = checkedCount(buffer.getInt(), MAX_MATERIALS);
            if (materialCount == 0) throw new IOException("Empty hot terrain material palette");
            String[] materials = new String[materialCount];
            for (int material = 0; material < materialCount; material++) {
                int length = checkedCount(buffer.getInt(), MAX_STRING_BYTES);
                if (length > buffer.remaining()) throw new IOException("Truncated hot terrain material");
                byte[] encoded = new byte[length]; buffer.get(encoded);
                materials[material] = new String(encoded, StandardCharsets.UTF_8);
            }
            int sourceKind=checkedCount(buffer.getInt(),1);QuadMesh mesh;
            int[] words=null,corners=null;
            if(sourceKind==1){
                int length=checkedCount(buffer.getInt(),64*1024*1024);
                if(length>buffer.remaining())throw new IOException("Truncated compact hot mesh");
                byte[] encoded=new byte[length];buffer.get(encoded);mesh=QuadMesh.fromCompactRecordEncoding(encoded,materials);
                if(mesh.quadCount()!=quads)throw new IOException("Invalid compact hot mesh count");
            }else{
                long wordsLength=(long)quads*8;if(wordsLength*4>buffer.remaining())throw new IOException("Truncated hot mesh");
                words=new int[(int)wordsLength];buffer.get(words);
                int cornerLength=checkedCount(buffer.getInt(),QuadMesh.MAX_QUADS*5);
                if(cornerLength!=0&&cornerLength!=quads*5||(long)cornerLength*4>buffer.remaining())throw new IOException("Invalid hot mesh corners");
                corners=new int[cornerLength];buffer.get(corners);mesh=null;
            }
            var bounds=new QuadMesh.Bounds(buffer.getFloat(),buffer.getFloat(),buffer.getFloat(),buffer.getFloat(),buffer.getFloat(),buffer.getFloat());
            long hash=buffer.getLong();
            if(sourceKind==1){
                if(!mesh.bounds().equals(bounds)||mesh.contentHash()!=hash)throw new IOException("Compact hot mesh identity mismatch");
            }else mesh=quads==0?QuadMesh.empty():QuadMesh.fromVerifiedSnapshot(words,quads,materials,corners,bounds,hash);
            if (tiles.put(key, new RenderTile(key, minY, mesh,null,error,stamp,knownEmpty)) != null || !known.contains(key))
                throw new IOException("Duplicate or unknown hot terrain tile");
            int partCount = checkedCount(buffer.getInt(), MAX_PARTS);
            int textured=checkedCount(buffer.getInt(),quads), detail=checkedCount(buffer.getInt(),quads);
            int cutout=checkedCount(buffer.getInt(),quads), translucent=checkedCount(buffer.getInt(),quads);
            int usedCount=checkedCount(buffer.getInt(),Math.min(MAX_MATERIALS*6,quads));
            var used=new java.util.ArrayList<PackedGeometry.Material>(usedCount);
            for(int material=0;material<usedCount;material++)
                used.add(new PackedGeometry.Material(buffer.getInt(),buffer.getInt()));
            var parts=new java.util.ArrayList<PackedGeometry.Part>(partCount);
            for(int part=0;part<partCount;part++) {
                int count=checkedCount(buffer.getInt(),quads), length=checkedCount(buffer.getInt(),MAX_PART_BYTES);
                int format;
                format=buffer.getInt();
                boolean rectangle=(format&3)==1||(format&3)==2,detailAttributes=(format&3)==3||(format&12)!=0;
                int layerMask=buffer.getInt();
                float cx=buffer.getFloat(),cy=buffer.getFloat(),cz=buffer.getFloat();
                if(length>buffer.remaining())throw new IOException("Truncated packed hot terrain part");
                byte[] data=new byte[length];buffer.get(data);
                parts.add(new PackedGeometry.Part(count,length,rectangle,detailAttributes,layerMask,cx,cy,cz,data,format));
            }
            var packed=new PackedGeometry(parts,used,quads,textured,detail,cutout,translucent);
            packedTiles.put(key,packed.forActiveCodec(mesh).compactForResidency());
            if(!mesh.hasCompactRecords()&&QuadMesh.compactResidencyEnabled()&&mesh.byteSize()>=16384){
                try(var lease=dev.farfield.lod.selection.SnapshotLease.tryAcquire(workBudget,mesh.byteSize()*3L+65536)){
                    if(lease!=null){var compact=mesh.compactForResidency();
                        if(compact!=mesh){var old=tiles.get(key);tiles.put(key,new RenderTile(key,old.minY(),compact,null,old.lodError(),old.cacheStamp(),old.knownEmpty()));}}
                }
            }
        }
        if (buffer.remaining() != 0) throw new IOException("Hot terrain trailing bytes");
        buffer.verify();
        var data=new Data(window, known, tiles, packedTiles,completeIndex);
        if(lookup==null)return new ReadResult(data,completeIndex?"hit-full-index":"hit-partial-index",tiles.size(),0,0);
        var result=verify(data,expected,lookup,matchingRevisions&&matchingWindow);
        String reason=!matchingRevisions?"partial-revision-changed":!matchingWindow?"partial-window-changed":result.reason();
        return new ReadResult(result.data().tiles().isEmpty()?null:result.data(),reason,result.storedTiles(),result.staleTiles(),result.outsideTiles());
        }

    }

    private static final class SnapshotInput implements AutoCloseable {
        private final CRC32C crc=new CRC32C();
        private final java.io.InputStream raw;
        private final DataInputStream in;
        private final byte[] integers=new byte[128*1024];
        private final java.nio.IntBuffer integerView=ByteBuffer.wrap(integers).asIntBuffer();
        private long remaining;
        SnapshotInput(Path source,long bytes)throws IOException {
            remaining=bytes;
            raw=Files.newInputStream(source);
            // Hash blocks before buffering. With CheckedInputStream outside the
            // buffer every decoded int updated CRC once per byte. Limit the
            // payload so read-ahead never includes the checksum footer itself.
            var payload=new java.io.InputStream(){
                private long unread=bytes;
                @Override public int read()throws IOException{
                    if(unread==0)return -1;int value=raw.read();if(value>=0)unread--;return value;
                }
                @Override public int read(byte[] target,int offset,int length)throws IOException{
                    java.util.Objects.checkFromIndexSize(offset,length,target.length);
                    if(length==0)return 0;if(unread==0)return -1;
                    int count=raw.read(target,offset,(int)Math.min(length,unread));if(count>0)unread-=count;return count;
                }
                @Override public void close()throws IOException{raw.close();}
            };
            in=new DataInputStream(new BufferedInputStream(new CheckedInputStream(payload,crc),128*1024));
        }
        long remaining(){return remaining;}
        private void take(long bytes)throws IOException {
            if(bytes>remaining)throw new java.io.EOFException("Truncated hot terrain snapshot");
            remaining-=bytes;
        }
        int getInt()throws IOException{take(4);return in.readInt();}
        long getLong()throws IOException{take(8);return in.readLong();}
        float getFloat()throws IOException{return Float.intBitsToFloat(getInt());}
        byte get()throws IOException{take(1);return in.readByte();}
        void get(byte[] target)throws IOException{take(target.length);in.readFully(target);}
        void get(int[] target)throws IOException {
            take((long)target.length*Integer.BYTES);
            for(int offset=0;offset<target.length;) {
                int count=Math.min(integerView.capacity(),target.length-offset);
                in.readFully(integers,0,count*Integer.BYTES);
                integerView.get(0,target,offset,count);
                offset+=count;
            }
        }
        void verify()throws IOException {
            int expected=(int)crc.getValue();
            var footer=new DataInputStream(raw);
            if(remaining!=0||footer.readInt()!=expected||footer.read()!=-1)throw new IOException("Hot terrain checksum mismatch");
        }
        public void close()throws IOException{in.close();}
    }
    private static void readKeyInto(SnapshotInput in, PersistentKeySet.Mutable target)throws IOException {
        int level=in.getInt(),x=in.getInt(),y=in.getInt(),z=in.getInt();
        long pk=LodNodeKey.pack(level,x,y,z);
        if(pk!=LodNodeKey.UNPACKED && level>=0 && level<=LodNodeKey.MAX_LEVEL) {
            long span = 1L << level;
            long ox = x * span * 16, oy = y * span * 16, oz = z * span * 16;
            if (ox >= Integer.MIN_VALUE && ox + span * 16 <= (long) Integer.MAX_VALUE + 1
                    && oy >= Integer.MIN_VALUE && oy + span * 16 <= (long) Integer.MAX_VALUE + 1
                    && oz >= Integer.MIN_VALUE && oz + span * 16 <= (long) Integer.MAX_VALUE + 1) {
                target.addPacked(pk);
                return;
            }
        }
        try{target.add(new LodNodeKey(level,x,y,z));}
        catch(IllegalArgumentException invalid){throw new IOException("Invalid hot terrain node",invalid);}
    }
    private static LodNodeKey readKey(SnapshotInput in)throws IOException {
        try{return new LodNodeKey(in.getInt(),in.getInt(),in.getInt(),in.getInt());}
        catch(IllegalArgumentException invalid){throw new IOException("Invalid hot terrain node",invalid);}
    }
    private static StreamingWindow readWindow(SnapshotInput in)throws IOException {
        return new StreamingWindow(in.getInt(),in.getInt(),in.getInt(),in.getInt(),in.getInt(),in.getInt(),in.getInt(),in.getInt());
    }

    private static int checkedCount(int value, int maximum) throws IOException {
        if (value < 0 || value > maximum) throw new IOException("Invalid hot terrain count");
        return value;
    }
    private static void writeKey(DataOutputStream out, LodNodeKey key) throws IOException {
        out.writeInt(key.level()); out.writeInt(key.x()); out.writeInt(key.y()); out.writeInt(key.z());
    }
    private static LodNodeKey readKey(ByteBuffer in) throws IOException {
        try { return new LodNodeKey(in.getInt(), in.getInt(), in.getInt(), in.getInt()); }
        catch (IllegalArgumentException invalid) { throw new IOException("Invalid hot terrain node", invalid); }
    }
    private static void writeWindow(DataOutputStream out, StreamingWindow window) throws IOException {
        out.writeInt(window.centerChunkX()); out.writeInt(window.centerSectionY()); out.writeInt(window.centerChunkZ());
        out.writeInt(window.nearChunks()); out.writeInt(window.distanceChunks());
        out.writeInt(window.minY()); out.writeInt(window.height()); out.writeInt(window.maxLevel());
    }
    private static StreamingWindow readWindow(ByteBuffer in) {
        return new StreamingWindow(in.getInt(), in.getInt(), in.getInt(), in.getInt(), in.getInt(),
                in.getInt(), in.getInt(), in.getInt());
    }
}
