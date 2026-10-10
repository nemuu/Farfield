package dev.farfield.client.cache;

import dev.farfield.client.render.RenderTile;
import dev.farfield.client.render.PackedGeometry;
import dev.farfield.lod.QuadMesh;
import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.selection.StreamingWindow;
import java.io.BufferedOutputStream;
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

/** One verified window of premeshed CPU geometry; disposable when database content changes. */
public final class HotTerrainSnapshot {
    private static final int MAGIC = 0x46464853, VERSION = 4;
    private static final int MATERIAL_MAGIC = 0x46464d53, MATERIAL_VERSION = 1;
    private static final int RECENT_MAGIC = 0x46465248, RECENT_VERSION = 1;
    private static final long MAX_FILE_BYTES = 256L * 1024 * 1024;
    private static final int MAX_NODES = 65_536, MAX_MATERIALS = 65_536, MAX_STRING_BYTES = 4096;
    private static final int MAX_PARTS = 65_536, MAX_PART_BYTES = 1024 * 1024;
    private static final String FILE = "hot-terrain-v4.bin";
    private static final String MATERIAL_FILE = "hot-materials-v1.bin";
    private static final String RECENT_FILE = "recent-hot-terrain-v1.bin";

    public record Recent(Path bakedDirectory,long sourceRevision,long derivedRevision,StreamingWindow window) {}

    public record Data(StreamingWindow window, Set<LodNodeKey> known, Map<LodNodeKey,RenderTile> tiles,
                       Map<LodNodeKey,PackedGeometry> packed) {
        public Data(StreamingWindow window, Set<LodNodeKey> known, Map<LodNodeKey,RenderTile> tiles) {
            this(window,known,tiles,Map.of());
        }
        public Data {
            known = Set.copyOf(known);
            tiles = Map.copyOf(tiles);
            packed = Map.copyOf(packed);
            if (known.size() > MAX_NODES || tiles.size() > MAX_NODES || !known.containsAll(tiles.keySet())
                    || !tiles.keySet().containsAll(packed.keySet()))
                throw new IllegalArgumentException("Invalid hot terrain coverage");
        }
    }

    private HotTerrainSnapshot() {}

    public static Path path(Path bakedDirectory) { return bakedDirectory.resolve(FILE); }
    private static Path materialPath(Path bakedDirectory) { return bakedDirectory.resolve(MATERIAL_FILE); }

    public static void write(Path bakedDirectory, long sourceRevision, long derivedRevision, Data data) throws IOException {
        if (sourceRevision < 0 || derivedRevision < 0) throw new IllegalArgumentException("Negative terrain revision");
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
                out.writeInt(data.known().size()); out.writeInt(data.tiles().size());
                for (var key : data.known()) writeKey(out, key);
                for (var entry : data.tiles().entrySet()) {
                    var tile = entry.getValue();
                    if (!entry.getKey().equals(tile.key())) throw new IOException("Hot terrain key mismatch");
                    writeKey(out, entry.getKey()); out.writeInt(tile.minY());
                    var mesh = tile.mesh(); out.writeInt(mesh.quadCount());
                    var materials = mesh.materialKeys(); out.writeInt(materials.length);
                    for (String material : materials) {
                        byte[] encoded = material.getBytes(StandardCharsets.UTF_8);
                        if (encoded.length > MAX_STRING_BYTES) throw new IOException("Material key exceeds hot cache limit");
                        out.writeInt(encoded.length); out.write(encoded);
                    }
                    for (int word : mesh.words()) out.writeInt(word);
                    int[] corners = mesh.cornerAttributes(); out.writeInt(corners.length);
                    for (int word : corners) out.writeInt(word);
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
                        out.writeBoolean(part.rectangle());out.writeBoolean(part.detailAttributes());
                        out.writeInt(part.layerMask());
                        out.writeFloat(part.centerX());out.writeFloat(part.centerY());out.writeFloat(part.centerZ());
                        out.write(part.data());
                    }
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

    private static void writeRecent(Path bakedDirectory,long sourceRevision,long derivedRevision,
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
        Path source = path(bakedDirectory);
        if (!Files.isRegularFile(source)) return null;
        long size = Files.size(source);
        if (size < 64 || size > MAX_FILE_BYTES) throw new IOException("Invalid hot terrain file size");
        // A stale global revision or a different window is common after captures
        // and travel. Reject it before reading and hashing a 100+ MiB payload.
        try (var header = new DataInputStream(Files.newInputStream(source))) {
            if (header.readInt() != MAGIC || header.readInt() != VERSION
                    || header.readLong() != sourceRevision || header.readLong() != derivedRevision)
                return null;
            byte[] encodedWindow = header.readNBytes(32);
            if (encodedWindow.length != 32 || !readWindow(ByteBuffer.wrap(encodedWindow)).equals(expected)) return null;
        }
        byte[] bytes = Files.readAllBytes(source);
        var crc = new CRC32C(); crc.update(bytes, 0, bytes.length - 4);
        var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        int expectedCrc = ByteBuffer.wrap(bytes, bytes.length - 4, 4).getInt();
        if ((int) crc.getValue() != expectedCrc) throw new IOException("Hot terrain checksum mismatch");
        if (buffer.getInt() != MAGIC || buffer.getInt() != VERSION) return null;
        if (buffer.getLong() != sourceRevision || buffer.getLong() != derivedRevision) return null;
        StreamingWindow window = readWindow(buffer);
        if (!window.equals(expected)) return null;
        int knownCount = checkedCount(buffer.getInt(), MAX_NODES), tileCount = checkedCount(buffer.getInt(), MAX_NODES);
        var known = new HashSet<LodNodeKey>(knownCount);
        for (int i = 0; i < knownCount; i++) known.add(readKey(buffer));
        if (known.size() != knownCount) throw new IOException("Duplicate hot terrain metadata key");
        var tiles = new HashMap<LodNodeKey,RenderTile>(tileCount);
        var packedTiles = new HashMap<LodNodeKey,PackedGeometry>(tileCount);
        for (int i = 0; i < tileCount; i++) {
            LodNodeKey key = readKey(buffer);
            int minY = buffer.getInt(), quads = checkedCount(buffer.getInt(), QuadMesh.MAX_QUADS);
            int materialCount = checkedCount(buffer.getInt(), MAX_MATERIALS);
            if (materialCount == 0) throw new IOException("Empty hot terrain material palette");
            String[] materials = new String[materialCount];
            for (int material = 0; material < materialCount; material++) {
                int length = checkedCount(buffer.getInt(), MAX_STRING_BYTES);
                if (length > buffer.remaining()) throw new IOException("Truncated hot terrain material");
                byte[] encoded = new byte[length]; buffer.get(encoded);
                materials[material] = new String(encoded, StandardCharsets.UTF_8);
            }
            long wordsLength = (long) quads * QuadMesh.WORDS_PER_QUAD;
            if (wordsLength * 4 > buffer.remaining()) throw new IOException("Truncated hot terrain mesh");
            int[] words = new int[(int) wordsLength];
            for (int word = 0; word < words.length; word++) words[word] = buffer.getInt();
            int cornerLength = checkedCount(buffer.getInt(), QuadMesh.MAX_QUADS * QuadMesh.CORNER_WORDS);
            if (cornerLength != 0 && cornerLength != quads * QuadMesh.CORNER_WORDS)
                throw new IOException("Invalid hot terrain corner attributes");
            if ((long) cornerLength * 4 > buffer.remaining()) throw new IOException("Truncated hot terrain corners");
            int[] corners = new int[cornerLength];
            for (int corner = 0; corner < corners.length; corner++) corners[corner] = buffer.getInt();
            var bounds=new QuadMesh.Bounds(buffer.getFloat(),buffer.getFloat(),buffer.getFloat(),
                    buffer.getFloat(),buffer.getFloat(),buffer.getFloat());
            long hash=buffer.getLong();
            var mesh = quads == 0 ? QuadMesh.empty()
                    : QuadMesh.fromVerifiedSnapshot(words,quads,materials,corners,bounds,hash);
            if (tiles.put(key, new RenderTile(key, minY, mesh)) != null || !known.contains(key))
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
                boolean rectangle=buffer.get()!=0, detailAttributes=buffer.get()!=0;
                int layerMask=buffer.getInt();
                float cx=buffer.getFloat(),cy=buffer.getFloat(),cz=buffer.getFloat();
                if(length>buffer.remaining())throw new IOException("Truncated packed hot terrain part");
                byte[] data=new byte[length];buffer.get(data);
                parts.add(new PackedGeometry.Part(count,length,rectangle,detailAttributes,layerMask,cx,cy,cz,data));
            }
            packedTiles.put(key,new PackedGeometry(parts,used,quads,textured,detail,cutout,translucent));
        }
        if (buffer.position() != bytes.length - 4) throw new IOException("Hot terrain trailing bytes");
        return new Data(window, known, tiles, packedTiles);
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
