package dev.farfield.lod;

import java.util.Objects;

/**
 * Immutable 32-byte quad records; vertices retain their supplied winding.
 * Normal words 0..5 contain x0,y0,z0,...,z3 as twelve unsigned shorts in 1/16 blocks.
 * DETAIL uses signed-short base x/y in word 0 and base z in word 1; words 2..5
 * contain x/y/z in ten bits each, decoded as base + component/512 - 0.5.
 * Word 6 is material16 | light8<<16 | face3<<24 | layer2<<27 | DETAIL<<29.
 * Word 7 is shaded legacy/native ARGB, or unshaded normal-material tint ARGB.
 * All positions are relative to (chunkX*16, minY, chunkZ*16), independent of cell size.
 */
public final class QuadMesh {
    public static final int WORDS_PER_QUAD = 8;
    public static final int BYTES_PER_QUAD = 32;
    public static final int DETAIL_FLAG = 1 << 29;
    public static final int COARSE_LIGHT_FLAG = 1 << 30;
    public static final int MAX_QUADS = 16_777_212 / 6;
    /** Matches the classic-alpha part cap; smaller meshes gain nothing from spatial ordering. */
    public static final int TRANSLUCENT_SORT_THRESHOLD = 512;
    public static final float MAX_NORMAL_COORDINATE = 65535 / 16f;
    private static final ThreadLocal<int[]> TRANSLATION_WORDS=ThreadLocal.withInitial(()->new int[8]);
    private static final int[] TRIANGLE_CORNERS = {0, 1, 2, 0, 2, 3};
    private static final QuadMesh EMPTY = new QuadMesh(new int[0], 0);
    private final int[] words;
    private final Object sourceIdentity;
    private final boolean metadataOnly;
    private CompactQuadSource records;
    public static final java.util.concurrent.atomic.LongAdder RECORD_MESHES=new java.util.concurrent.atomic.LongAdder();
    public static final java.util.concurrent.atomic.LongAdder SOURCE_EXPANSIONS=new java.util.concurrent.atomic.LongAdder();
    private final int quadCount;
    private final Bounds bounds;
    private volatile boolean contentHashComputed;
    private volatile long contentHash;
    private final String[] materialKeys;
    /** Four ARGB colors and four packed light bytes, per quad when present. */
    public static final int CORNER_WORDS = 5;
    private final int[] cornerAttributes;
    private final int cornerWordCount;
    private final int retainedEncodingBytes;
    private volatile SourceArrays decodedSource;
    private java.util.function.Supplier<SourceArrays> sourceLoader;
    private boolean scopedSource;
    private byte[] compactEncoding;
    private static final int MAX_COMPACT_SOURCE=8*1024*1024;
    private static final class ScopedSource {final SourceArrays data;int references;ScopedSource(SourceArrays data){this.data=data;}}
    private static final ThreadLocal<java.util.IdentityHashMap<QuadMesh,ScopedSource>> SOURCE_SCOPES=new ThreadLocal<>();

    /** Only compact GPU paths may drop source arrays; legacy render encoders retain their source. */
    public static boolean compactResidencyEnabled(){return !Boolean.getBoolean("farfield.disableCompactResidency")
            &&!Boolean.getBoolean("farfield.legacyGeometry")&&"compact".equals(System.getProperty("farfield.geometry","compact"));}
    public boolean compactSource(){return scopedSource;}
    public long residentSourceBytes(){return metadataOnly?0:records!=null?records.bytes():scopedSource?retainedEncodingBytes:(long)byteSize()+retainedEncodingBytes;}
    public long sourceWorkBytes(){return scopedSource?3L*byteSize()+65536:0;}
    /** An owned copy permits cache writeback without expanding an already packed source. */
    public byte[] compactEncoding(){return scopedSource?compactEncoding.clone():null;}
    public final class SourceScope implements AutoCloseable {
        private final ScopedSource entry;private final Thread thread=Thread.currentThread();private boolean closed;
        private SourceScope(ScopedSource entry){this.entry=entry;if(entry!=null)entry.references++;}
        public void close(){
            if(closed)return;if(Thread.currentThread()!=thread)throw new IllegalStateException("Source scope changed thread");closed=true;
            if(entry!=null&&--entry.references==0){var scopes=SOURCE_SCOPES.get();scopes.remove(QuadMesh.this);if(scopes.isEmpty())SOURCE_SCOPES.remove();}
        }
    }
    /** Expansion is temporary and must be covered by a live work reservation, never by a draw callback. */
    public SourceScope openSource(dev.farfield.lod.selection.SnapshotLease work){
        requireSource();
        if(!scopedSource)return new SourceScope(null);
        if(work==null||work.bytes()<sourceWorkBytes())throw new IllegalStateException("Compact source requires reserved expansion memory");
        var scopes=SOURCE_SCOPES.get();if(scopes!=null&&scopes.containsKey(this))return new SourceScope(scopes.get(this));
        var data=sourceLoader.get();
        if(data.words.length!=quadCount*WORDS_PER_QUAD||data.corners.length!=cornerWordCount)throw new IllegalStateException("Invalid compact source");
        if(scopes==null){scopes=new java.util.IdentityHashMap<>();SOURCE_SCOPES.set(scopes);}var entry=new ScopedSource(data);scopes.put(this,entry);
        return new SourceScope(entry);
    }
    public static QuadMesh fromVerifiedCompactSnapshot(int count,String[] keys,int cornerWords,Bounds bounds,long hash,byte[] encoded){
        int rawBytes=Math.addExact(Math.multiplyExact(count,BYTES_PER_QUAD),Math.multiplyExact(cornerWords,4));
        byte[] owned=encoded.clone();
        var mesh=fromVerifiedDeferredSnapshot(count,keys,cornerWords,bounds,hash,owned.length,()->{
            var raw=java.nio.ByteBuffer.wrap(com.github.luben.zstd.Zstd.decompress(owned,rawBytes));
            int[] words=new int[count*WORDS_PER_QUAD],corners=new int[cornerWords];
            for(int i=0;i<words.length;i++)words[i]=raw.getInt();for(int i=0;i<corners.length;i++)corners[i]=raw.getInt();
            return new SourceArrays(words,corners);
        });
        mesh.scopedSource=compactResidencyEnabled()&&rawBytes>=16384&&rawBytes<=MAX_COMPACT_SOURCE;
        if(mesh.scopedSource)mesh.compactEncoding=owned;
        return mesh;
    }
    /** Called by a budgeted build/cache worker after packed geometry has been produced. */
    public QuadMesh compactForResidency(){
        if(metadataOnly||records!=null||scopedSource||!compactResidencyEnabled()||byteSize()<16384||byteSize()>MAX_COMPACT_SOURCE)return this;
        var bytes=java.nio.ByteBuffer.allocate(byteSize());
        for(int word:sourceWords())bytes.putInt(word);for(int word:sourceCorners())bytes.putInt(word);
        byte[] encoded=com.github.luben.zstd.Zstd.compress(bytes.array(),1);
        if(encoded.length>=byteSize()*4L/5)return this;
        return fromVerifiedCompactSnapshot(quadCount,materialKeys,cornerWordCount,bounds,contentHash(),encoded);
    }

    /** Fresh arrays transferred by a verified cache; the supplier performs no database I/O. */
    public record SourceArrays(int[] words, int[] corners) {}

    private QuadMesh(int count, String[] keys, int cornerWords, Bounds bounds, long hash,int retainedEncodingBytes,
                     java.util.function.Supplier<SourceArrays> loader) {
        if(count<0||count>MAX_QUADS||retainedEncodingBytes<0||(cornerWords!=0&&cornerWords!=count*CORNER_WORDS))
            throw new IllegalArgumentException("Invalid deferred mesh dimensions");
        this.sourceIdentity=new Object();this.metadataOnly=false;
        this.quadCount=count;this.materialKeys=VoxelTile.checkedMaterialKeys(keys);this.cornerWordCount=cornerWords;
        this.words=null;this.cornerAttributes=null;
        this.retainedEncodingBytes=retainedEncodingBytes;
        this.bounds=Objects.requireNonNull(bounds);this.contentHash=hash;this.contentHashComputed=true;this.sourceLoader=Objects.requireNonNull(loader);
    }

    public static QuadMesh fromVerifiedDeferredSnapshot(int count,String[] keys,int cornerWords,Bounds bounds,long hash,int retainedEncodingBytes,
                                                        java.util.function.Supplier<SourceArrays> loader) {
        return new QuadMesh(count,keys,cornerWords,bounds,hash,retainedEncodingBytes,loader);
    }
    /** A token has no reference back to the source arrays or their mesh owner. */
    public Object sourceIdentity(){return sourceIdentity;}
    public boolean sourceAvailable(){return !metadataOnly;}
    /** Immutable ownership handoff: existing workers keep their original source, never a mutated mesh. */
    public QuadMesh withoutCpuPayload(){return metadataOnly?this:new QuadMesh(this);}
    private QuadMesh(QuadMesh source){
        sourceIdentity=source.sourceIdentity;metadataOnly=true;words=null;cornerAttributes=null;
        quadCount=source.quadCount;bounds=source.bounds;contentHash=source.contentHash;contentHashComputed=source.contentHashComputed;
        materialKeys=source.materialKeys;cornerWordCount=source.cornerWordCount;retainedEncodingBytes=0;
    }
    private QuadMesh(int quadCount,Bounds bounds,long contentHash){
        if(quadCount<=0||quadCount>MAX_QUADS)throw new IllegalArgumentException("Invalid GPU quad count: "+quadCount);
        this.sourceIdentity=new Object();this.metadataOnly=true;this.words=null;this.cornerAttributes=null;
        this.quadCount=quadCount;this.bounds=Objects.requireNonNull(bounds,"bounds");
        this.contentHash=contentHash;this.contentHashComputed=true;
        this.materialKeys=new String[]{""};this.cornerWordCount=0;this.retainedEncodingBytes=0;
    }
    /** Metadata-only mesh whose geometry was generated directly on the GPU without a CPU payload. */
    public static QuadMesh gpuProduced(int quadCount,Bounds bounds,long contentHash){
        return new QuadMesh(quadCount,bounds,contentHash);
    }
    private void requireSource(){if(metadataOnly)throw new IllegalStateException("CPU geometry payload is not resident; reload it on the I/O worker before encoding");}
    public boolean sourceMaterialized(){return words!=null||decodedSource!=null;}
    /** Fixed conservative charge, including overlap if a CPU fallback later expands the source. */
    public int retainedEncodingBytes(){return retainedEncodingBytes;}
    private int[] sourceWords(){
        if(records!=null){SOURCE_EXPANSIONS.increment();int[] result=new int[quadCount*8];for(int q=0;q<quadCount;q++)records.copyWords(q,result,q*8);return result;}
        return words!=null?words:sourceArrays().words;
    }
    private int[] sourceCorners(){
        if(records!=null){int[] result=new int[cornerWordCount];for(int i=0;i<result.length;i++)result[i]=records.physicalCorner(i/5,i%5);return result;}
        return cornerAttributes!=null?cornerAttributes:sourceArrays().corners;
    }
    private SourceArrays sourceArrays(){
        requireSource();
        if(scopedSource){var scopes=SOURCE_SCOPES.get();var data=scopes==null?null:scopes.get(this);
            if(data==null)throw new IllegalStateException("Compact source accessed outside a budgeted worker scope");return data.data;}
        SourceArrays ready=decodedSource;if(ready!=null)return ready;
        synchronized(this){
            if(decodedSource==null){
                SourceArrays data=sourceLoader.get();
                if(data.words.length!=quadCount*WORDS_PER_QUAD||data.corners.length!=cornerWordCount)
                    throw new IllegalStateException("Invalid deferred mesh payload");
                sourceLoader=null;decodedSource=data;
            }
            return decodedSource;
        }
    }

    private QuadMesh(CompactQuadSource source,String[] keys){
        this(source,keys,null);
    }
    private QuadMesh(CompactQuadSource source,String[] keys,Bounds precomputedBounds){
        this.sourceIdentity=new Object();this.metadataOnly=false;
        records=source;words=null;cornerAttributes=null;quadCount=source.count();materialKeys=VoxelTile.checkedMaterialKeys(keys);
        cornerWordCount=source.hasCorners?quadCount*CORNER_WORDS:0;retainedEncodingBytes=0;
        bounds=precomputedBounds!=null?precomputedBounds:source.measureBounds();contentHashComputed=false;RECORD_MESHES.increment();
    }
    static QuadMesh fromCompactSource(CompactQuadSource source,String[] keys){return new QuadMesh(source,keys,null);}
    static QuadMesh fromCompactSource(CompactQuadSource source,String[] keys,Bounds precomputedBounds){return new QuadMesh(source,keys,precomputedBounds);}
    public boolean hasCompactRecords(){return records!=null;}
    public boolean hasUniqueCompactAttributes(){return records!=null&&records.hasUniqueAttributes();}
    public long compactAttribute(int id){return records.compactAttribute(id);}
    public int compactShapeFormat(int quad){offset(quad);return records==null?-1:records.shapeFormat(quad);}
    public int compactAttributeCount(){return records==null?0:records.attributes.length;}
    public int compactAttributeId(int quad){offset(quad);return records==null||records.records[quad*2]<0?-1:records.records[quad*2+1];}
    public float[] compactPartCenter(int sourceQuad,int count,int[] order){return records==null?null:records.partCenter(sourceQuad,count,order);}

    public byte[] compactRecordEncoding(){return records==null?null:records.encode();}
    public static QuadMesh fromCompactRecordEncoding(byte[] encoded,String[] keys){
        var checked=VoxelTile.checkedMaterialKeys(keys);return new QuadMesh(CompactQuadSource.decode(encoded,checked.length),checked);
    }
    /** Read-only logical access. A compact source never constructs a full mesh-sized word array. */
    public int encodedWord(int quad,int word){if(word<0||word>=8)throw new IndexOutOfBoundsException(word);offset(quad);return records!=null?records.word(quad,word):sourceWords()[quad*8+word];}
    public int metadata(int quad){offset(quad);return records!=null?records.metadata(quad):sourceWords()[quad*8+6];}
    public long compactRectangle(int quad){offset(quad);return records==null?-1:records.rectangle(quad);}
    public int compactGrid(int quad){offset(quad);return records==null?-1:records.grid(quad);}
    private static Bounds measureRecords(CompactQuadSource source){
        if(source.count()==0)return new Bounds(0,0,0,0,0,0);
        float[] bounds={Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,Float.NEGATIVE_INFINITY,Float.NEGATIVE_INFINITY,Float.NEGATIVE_INFINITY};
        for(int q=0;q<source.count();q++)source.includeBounds(q,bounds);
        return new Bounds(bounds[0],bounds[1],bounds[2],bounds[3],bounds[4],bounds[5]);
    }
    private static long hashRecords(CompactQuadSource source,String[] keys){
        long hash=0xcbf29ce484222325L^(source.count()*8);
        int[] words=new int[8];
        for(int q=0;q<source.count();q++){source.copyWords(q,words,0);for(int word:words)hash=(hash^Integer.toUnsignedLong(word))*0x100000001b3L;}
        for(int q=0;q<source.count();q++){
            if((source.metadata(q)&(DETAIL_FLAG|COARSE_LIGHT_FLAG))==0)continue;
            for(int c=0;c<4;c++)hash=(hash^Integer.toUnsignedLong(source.cornerColor(q,c)))*0x100000001b3L;
            int lights=0;for(int c=0;c<4;c++)lights|=source.cornerLight(q,c)<<(c*8);
            hash=(hash^Integer.toUnsignedLong(lights))*0x100000001b3L;
        }
        for(String key:keys){hash=(hash^key.length())*0x100000001b3L;for(int i=0;i<key.length();i++)hash=(hash^key.charAt(i))*0x100000001b3L;}
        hash=(hash^(hash>>>33))*0xff51afd7ed558ccdL;hash=(hash^(hash>>>33))*0xc4ceb9fe1a85ec53L;return hash^(hash>>>33);
    }

    public QuadMesh(int[] words, int quadCount) { this(words, quadCount, new String[]{""}); }
    public QuadMesh(int[] words, int quadCount, String[] materialKeys) {
        this(words, quadCount, materialKeys, new int[0]);
    }
    public QuadMesh(int[] words, int quadCount, String[] materialKeys, int[] cornerAttributes) {
        this(words, quadCount, materialKeys, cornerAttributes, false, null, 0);
    }
    private QuadMesh(int[] words, int quadCount, String[] materialKeys, int[] cornerAttributes, boolean ownsArrays) {
        this(words,quadCount,materialKeys,cornerAttributes,ownsArrays,null,0);
    }
    private QuadMesh(int[] words, int quadCount, String[] materialKeys, int[] cornerAttributes,
                     boolean ownsArrays, Bounds cachedBounds, long cachedHash) {
        this.sourceIdentity=new Object();this.metadataOnly=false;
        Objects.requireNonNull(words, "words");
        if (quadCount < 0 || quadCount > MAX_QUADS || (long) quadCount * WORDS_PER_QUAD != words.length)
            throw new IllegalArgumentException("Quad mesh requires eight words per quad within its size limit");
        this.words = ownsArrays ? words : words.clone();
        this.quadCount = quadCount;
        this.materialKeys = VoxelTile.checkedMaterialKeys(materialKeys);
        Objects.requireNonNull(cornerAttributes, "cornerAttributes");
        if (cornerAttributes.length != 0 && cornerAttributes.length != quadCount * CORNER_WORDS)
            throw new IllegalArgumentException("Corner attributes require five words per quad");
        this.cornerAttributes = ownsArrays ? cornerAttributes : cornerAttributes.clone();
        this.cornerWordCount=cornerAttributes.length;
        this.retainedEncodingBytes=0;
        this.bounds = cachedBounds == null ? validateAndMeasure(this.words, this.materialKeys.length,this.cornerAttributes.length!=0) : cachedBounds;
        this.contentHash = cachedBounds == null ? hashWords(this.words, this.materialKeys, this.cornerAttributes) : cachedHash;
        this.contentHashComputed = true;
    }

    /** The snapshot checksum covers these arrays and the saved validation result. */
    public static QuadMesh fromVerifiedSnapshot(int[] words, int quadCount, String[] materialKeys,
                                                int[] cornerAttributes, Bounds bounds, long contentHash) {
        return new QuadMesh(words,quadCount,materialKeys,cornerAttributes,true,Objects.requireNonNull(bounds),contentHash);
    }

    public static QuadMesh empty() { return EMPTY; }
    /** Internal builder handoff: arrays are fresh, exact-sized and never returned to a scratch pool. */
    static QuadMesh takeOwnership(int[] words, int count, String[] keys, int[] attributes) {
        return new QuadMesh(words, count, keys, attributes, true);
    }
    public int[] words() { return records!=null?sourceWords():sourceWords().clone(); }
    int wordAt(int index) { return records!=null?records.word(index/8,index%8):sourceWords()[index]; }
    int materialKeyCount() { return materialKeys.length; }
    String materialKeyAt(int index) { return materialKeys[index]; }
    public String[] materialKeys() { return materialKeys.clone(); }
    /** Packed per-corner color/light words for persistent premeshed caches. */
    public int[] cornerAttributes() { return records!=null?sourceCorners():sourceCorners().clone(); }
    public int quadCount() { return quadCount; }
    public int vertexCount() { return quadCount * 6; }
    public int byteSize() { return quadCount * BYTES_PER_QUAD + cornerWordCount * Integer.BYTES; }
    public boolean hasCornerAttributes() { return cornerWordCount != 0; }
    public int cornerColor(int quad, int corner) {
        if (corner < 0 || corner > 3) throw new IndexOutOfBoundsException("Corner outside quad");
        offset(quad);
        if(records!=null)return records.cornerColor(quad,corner);
        return cornerWordCount == 0 || !isDetail(quad) ? color(quad) : sourceCorners()[quad * CORNER_WORDS + corner];
    }
    public int cornerLight(int quad, int corner) {
        if (corner < 0 || corner > 3) throw new IndexOutOfBoundsException("Corner outside quad");
        offset(quad);
        if(records!=null)return records.cornerLight(quad,corner);
        return cornerWordCount == 0 || !hasCornerLights(quad) ? light(quad)
                : (sourceCorners()[quad * CORNER_WORDS + 4] >>> (corner * 8)) & 255;
    }
    public void copyCornerAttributes(int quad, int[] target, int targetQuad) {
        if(records!=null){
            offset(quad);int to=targetQuad*CORNER_WORDS;
            for(int c=0;c<4;c++)target[to+c]=cornerColor(quad,c);
            int lights=0;for(int c=0;c<4;c++)lights|=cornerLight(quad,c)<<(c*8);target[to+4]=lights;return;
        }
        int offset=offset(quad),to=targetQuad*CORNER_WORDS;int[] source=sourceWords();int metadata=source[offset+6];
        if(cornerWordCount!=0&&(metadata&DETAIL_FLAG)!=0){System.arraycopy(sourceCorners(),quad*CORNER_WORDS,target,to,CORNER_WORDS);return;}
        int color=source[offset+7];for(int c=0;c<4;c++)target[to+c]=color;
        int light=(metadata>>>16)&255;
        target[to+4]=cornerWordCount!=0&&(metadata&COARSE_LIGHT_FLAG)!=0?sourceCorners()[quad*CORNER_WORDS+4]:light*0x01010101;
    }
    /** Exact integer translation/remap of verified records; failure leaves the destination unchanged.
     * Canonicalize detail bases just as decode/writeQuad did, including quantization boundary ties.
     */
    void copyTranslated(int quad,int[] target,int targetQuad,int material,int dx,int dy,int dz){
        int at=offset(quad);int[] source;
        if(records!=null){source=TRANSLATION_WORDS.get();records.copyWords(quad,source,0);at=0;}else source=sourceWords();
        if(targetQuad<0||(long)targetQuad*8+8>target.length||material<0||material>65535)throw new IllegalArgumentException("Invalid translated quad target");
        int to=targetQuad*8,metadata=source[at+6];
        if((metadata&DETAIL_FLAG)!=0){
            int bx=(short)source[at],by=(short)(source[at]>>>16),bz=(short)source[at+1];
            // At very large signed bases, float addition itself rounds. Preserve the
            // public decoder's historical result for those uncommon external meshes.
            if(Math.abs((long)bx)>8192||Math.abs((long)by)>8192||Math.abs((long)bz)>8192
                    ||Math.abs((long)bx+dx)>8192||Math.abs((long)by+dy)>8192||Math.abs((long)bz+dz)>8192){
                float[] positions=new float[12];for(int c=0;c<4;c++)for(int axis=0;axis<3;axis++)positions[c*3+axis]=coordinate(source,at,c,axis)+(axis==0?dx:axis==1?dy:dz);
                writeQuad(target,targetQuad,positions,material,(metadata>>>16)&255,(metadata>>>24)&7,(metadata>>>27)&3,source[at+7],true);return;
            }
            int minX=1023,minY=1023,minZ=1023,maxX=0,maxY=0,maxZ=0;
            for(int c=0;c<4;c++){int word=source[at+2+c],x=word&1023,y=(word>>>10)&1023,z=(word>>>20)&1023;
                minX=Math.min(minX,x);minY=Math.min(minY,y);minZ=Math.min(minZ,z);maxX=Math.max(maxX,x);maxY=Math.max(maxY,y);maxZ=Math.max(maxZ,z);}
            int sx=Math.floorDiv(minX+maxX-512,1024),sy=Math.floorDiv(minY+maxY-512,1024),sz=Math.floorDiv(minZ+maxZ-512,1024);
            if(minX-sx*512<0||maxX-sx*512>1023||minY-sy*512<0||maxY-sy*512>1023||minZ-sz*512<0||maxZ-sz*512>1023)
                throw new IllegalArgumentException("Translated detail exceeds local coordinate range");
            target[to]=((bx+dx+sx)&65535)|((by+dy+sy)<<16);target[to+1]=(bz+dz+sz)&65535;
            for(int c=0;c<4;c++){int word=source[at+2+c];target[to+2+c]=((word&1023)-sx*512)|(((word>>>10)&1023)-sy*512)<<10|(((word>>>20)&1023)-sz*512)<<20;}
        }else{
            // Check every component before writing, without decoding to float and requantizing it.
            for(int i=0;i<12;i++){long value=((source[at+i/2]>>>((i&1)*16))&65535)+(i%3==0?(long)dx:i%3==1?(long)dy:dz)*16;
                if(value<0||value>65535)throw new IllegalArgumentException("Translated normal coordinate out of range");}
            for(int i=0;i<6;i++){int a=i*2,b=a+1;int lo=(source[at+i]&65535)+(a%3==0?dx:a%3==1?dy:dz)*16;
                int hi=(source[at+i]>>>16)+(b%3==0?dx:b%3==1?dy:dz)*16;target[to+i]=lo|(hi<<16);}
        }
        target[to+6]=(metadata&0xffff0000)|material;target[to+7]=source[at+7];
    }
    public Bounds bounds() { return bounds; }
    public long contentHash() {
        if (!contentHashComputed) {
            if (metadataOnly) {
                long h = 0xcbf29ce484222325L;
                h = (h ^ quadCount) * 0x100000001b3L;
                h = (h ^ System.identityHashCode(sourceIdentity)) * 0x100000001b3L;
                h = (h ^ (bounds != null ? bounds.hashCode() : 0)) * 0x100000001b3L;
                contentHash = h;
            } else {
                contentHash = records != null ? hashRecords(records, materialKeys)
                        : hashWords(sourceWords(), materialKeys, sourceCorners());
            }
            contentHashComputed = true;
        }
        return contentHash;
    }
    public int materialId(int quad) { return metadata(quad) & 65535; }
    public int light(int quad) { return (metadata(quad) >>> 16) & 255; }
    public int face(int quad) { return (metadata(quad) >>> 24) & 7; }
    public int layer(int quad) { return (metadata(quad) >>> 27) & 3; }
    public boolean isDetail(int quad) { return (metadata(quad) & DETAIL_FLAG) != 0; }
    public boolean hasCornerLights(int quad) { return (metadata(quad) & (DETAIL_FLAG|COARSE_LIGHT_FLAG)) != 0; }
    public int color(int quad) { offset(quad);return records!=null?records.color(quad):sourceWords()[quad*8+7]; }

    /**
     * Keeps large transparent runs spatially local before fixed-size draw parts
     * are planned. This is a stable counting sort over 4鲁 Morton cells, performed
     * once on the mesh worker. It does not add quads or require per-frame uploads;
     * format boundaries can still affect the exact number of draw parts.
     */
    public QuadMesh spatiallyOrderTranslucent() {
        if (quadCount <= TRANSLUCENT_SORT_THRESHOLD) return this;
        int translucent = 0;
        for (int quad = 0; quad < quadCount; quad++) if (layer(quad) == 2) translucent++;
        if (translucent <= TRANSLUCENT_SORT_THRESHOLD) return this;
        int[] buckets = new int[quadCount], counts = new int[128];
        int opaque = 0;
        int previousBucket = -1;
        boolean ordered = true;
        for (int quad = 0; quad < quadCount; quad++) {
            if (layer(quad) != 2) {
                buckets[quad] = -1; opaque++;
                ordered &= previousBucket == -1;
                continue;
            }
            float x = 0, y = 0, z = 0;
            for (int corner = 0; corner < 4; corner++) {
                x += position(quad, corner, 0); y += position(quad, corner, 1); z += position(quad, corner, 2);
            }
            int bx = spatialBucket(x * .25f, bounds.minX(), bounds.maxX());
            int by = spatialBucket(y * .25f, bounds.minY(), bounds.maxY());
            int bz = spatialBucket(z * .25f, bounds.minZ(), bounds.maxZ());
            int morton = (bx & 1) | (by & 1) << 1 | (bz & 1) << 2
                    | (bx & 2) << 2 | (by & 2) << 3 | (bz & 2) << 4;
            int bucket = (isDetail(quad) ? 64 : 0) | morton;
            buckets[quad] = bucket; counts[bucket]++;
            ordered &= bucket >= previousBucket;
            previousBucket = bucket;
        }
        if (ordered) return this;
        int[] next = new int[counts.length];
        int cursor = opaque;
        for (int bucket = 0; bucket < counts.length; bucket++) { next[bucket] = cursor; cursor += counts[bucket]; }
        if(records!=null){
            int[] order=new int[quadCount];int nonTransparent=0;
            for(int q=0;q<quadCount;q++){int bucket=buckets[q];order[bucket<0?nonTransparent++:next[bucket]++]=q;}
            return new QuadMesh(records.reorder(order),materialKeys);
        }
        int[] words=sourceWords(),cornerAttributes=sourceCorners();
        int[] orderedWords = new int[words.length];
        int[] orderedAttributes = cornerAttributes.length == 0 ? new int[0] : new int[cornerAttributes.length];
        int nonTransparent = 0;
        for (int quad = 0; quad < quadCount; quad++) {
            int bucket = buckets[quad];
            int target = bucket < 0 ? nonTransparent++ : next[bucket]++;
            System.arraycopy(words, quad * WORDS_PER_QUAD, orderedWords, target * WORDS_PER_QUAD, WORDS_PER_QUAD);
            if (orderedAttributes.length != 0)
                System.arraycopy(cornerAttributes, quad * CORNER_WORDS, orderedAttributes, target * CORNER_WORDS, CORNER_WORDS);
        }
        return new QuadMesh(orderedWords, quadCount, materialKeys, orderedAttributes, true);
    }

    private static int spatialBucket(float value, float min, float max) {
        return max <= min ? 0 : Math.clamp((int) ((value - min) * 4.0f / (max - min)), 0, 3);
    }

    /** Accumulates a quad's exact bounds, using its rectangle parameters when present. */
    public void includeBounds(int quad,float[] target){
        offset(quad);if(target.length!=6)throw new IllegalArgumentException("Six bounds values required");
        if(records!=null){records.includeBounds(quad,target);return;}
        for(int c=0;c<4;c++)for(int a=0;a<3;a++){float v=position(quad,c,a);target[a]=Math.min(target[a],v);target[a+3]=Math.max(target[a+3],v);}
    }

    /** Reads exactly the quantized coordinate which either GPU mode must render. */
    public float position(int quad, int corner, int axis) {
        if (corner < 0 || corner > 3 || axis < 0 || axis > 2) throw new IndexOutOfBoundsException("Invalid quad corner/axis");
        offset(quad);return records!=null?records.position(quad,corner,axis):coordinate(sourceWords(),quad*8,corner,axis);
    }
    private int offset(int quad) {
        if (quad < 0 || quad >= quadCount) throw new IndexOutOfBoundsException("Quad outside mesh");
        return quad * WORDS_PER_QUAD;
    }

    /** quadIndex is a quad index, not a word offset. Failure leaves the target unchanged. */
    public static void writeQuad(int[] words, int quadIndex, float[] positions12,
                                 int material, int light, int face, int layer, int argb, boolean detail) {
        Objects.requireNonNull(words, "words");
        Objects.requireNonNull(positions12, "positions12");
        if (quadIndex < 0 || (long) quadIndex * WORDS_PER_QUAD + WORDS_PER_QUAD > words.length
                || positions12.length != 12 || material < 0 || material > 65535
                || light < 0 || light > 255 || face < 0 || face > 5 || layer < 0 || layer > 2)
            throw new IllegalArgumentException("Invalid quad target, positions or metadata");
        // Two bounded passes avoid allocating a temporary record for each face.
        int bx = 0, by = 0, bz = 0;
        if (detail) {
            bx = detailBase(positions12, 0); by = detailBase(positions12, 1); bz = detailBase(positions12, 2);
            for (int corner = 0; corner < 4; corner++) {
                detailComponent(positions12[corner * 3], bx);
                detailComponent(positions12[corner * 3 + 1], by);
                detailComponent(positions12[corner * 3 + 2], bz);
            }
        } else for (float coordinate : positions12) normalComponent(coordinate);
        int offset = quadIndex * WORDS_PER_QUAD;
        if (detail) {
            words[offset] = (bx & 65535) | (by << 16);
            words[offset + 1] = bz & 65535;
            for (int corner = 0; corner < 4; corner++) words[offset + 2 + corner] = detailComponent(positions12[corner * 3], bx)
                    | detailComponent(positions12[corner * 3 + 1], by) << 10
                    | detailComponent(positions12[corner * 3 + 2], bz) << 20;
        } else {
            for (int pair = 0; pair < 6; pair++) words[offset + pair] = normalComponent(positions12[pair * 2])
                    | normalComponent(positions12[pair * 2 + 1]) << 16;
        }
        words[offset + 6] = material | light << 16 | face << 24 | layer << 27 | (detail ? DETAIL_FLAG : 0);
        words[offset + 7] = argb;
    }

    private static int normalComponent(float value) {
        if (!Float.isFinite(value) || value < 0 || value > MAX_NORMAL_COORDINATE)
            throw new IllegalArgumentException("Normal coordinate outside unsigned 1/16-block range: " + value);
        return Math.round(value * 16);
    }
    private static int detailBase(float[] positions, int axis) {
        double min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY;
        for (int corner = 0; corner < 4; corner++) {
            float value = positions[corner * 3 + axis];
            if (!Float.isFinite(value)) throw new IllegalArgumentException("Nonfinite detail coordinate");
            min = Math.min(min, value); max = Math.max(max, value);
        }
        double base = Math.floor((min + max) / 2);
        if (base < Short.MIN_VALUE || base > Short.MAX_VALUE) throw new IllegalArgumentException("Detail base exceeds signed-short range");
        return (int) base;
    }
    private static int detailComponent(float position, int base) {
        long quantized = Math.round(((double) position - base + 0.5) * 512);
        if (quantized < 0 || quantized > 1023) throw new IllegalArgumentException("Detail quad exceeds its local ten-bit coordinate range");
        return (int) quantized;
    }
    private static float coordinate(int[] words, int offset, int corner, int axis) {
        if ((words[offset + 6] & DETAIL_FLAG) != 0) {
            int base = switch (axis) {
                case 0 -> (short) words[offset];
                case 1 -> (short) (words[offset] >>> 16);
                default -> (short) words[offset + 1];
            };
            return base + ((words[offset + 2 + corner] >>> (axis * 10)) & 1023) / 512f - 0.5f;
        }
        int component = corner * 3 + axis;
        return ((words[offset + component / 2] >>> ((component & 1) * 16)) & 65535) / 16f;
    }

    /** Diagnostic expansion preserves supplied winding, color and quantized positions. */
    public LodMesh expand() {
        int vertices = vertexCount();
        float[] positions = new float[vertices * 3];
        int[] colors = new int[vertices];
        int vertex = 0;
        for (int quad = 0; quad < quadCount; quad++) {
            int offset = quad * WORDS_PER_QUAD;
            for (int corner : TRIANGLE_CORNERS) {
                for (int axis = 0; axis < 3; axis++) positions[vertex * 3 + axis] = position(quad,corner,axis);
                colors[vertex++] = cornerColor(quad, corner);
            }
        }
        return new LodMesh(positions, colors, vertices);
    }

    private static Bounds validateAndMeasure(int[] words, int materialCount, boolean hasAttributes) {
        if (words.length == 0) return new Bounds(0, 0, 0, 0, 0, 0);
        float minX = Float.POSITIVE_INFINITY, minY = minX, minZ = minX;
        float maxX = Float.NEGATIVE_INFINITY, maxY = maxX, maxZ = maxX;
        int nx=65536,ny=65536,nz=65536,xx=-1,xy=-1,xz=-1;
        for (int offset = 0; offset < words.length; offset += WORDS_PER_QUAD) {
            int metadata = words[offset + 6];
            if ((metadata & 0x80000000) != 0 || ((metadata >>> 24) & 7) >= 6
                    || (metadata & (DETAIL_FLAG|COARSE_LIGHT_FLAG)) == (DETAIL_FLAG|COARSE_LIGHT_FLAG)
                    || (metadata & COARSE_LIGHT_FLAG) != 0 && !hasAttributes
                    || (metadata & 65535) >= materialCount || ((metadata >>> 27) & 3) > 2)
                throw new IllegalArgumentException("Malformed quad metadata at word " + offset);
            if ((metadata & DETAIL_FLAG) != 0) {
                if ((words[offset + 1] & 0xffff0000) != 0) throw new IllegalArgumentException("Reserved detail base bits are nonzero");
                int a=words[offset+2],b=words[offset+3],c=words[offset+4],d=words[offset+5];
                if (((a|b|c|d) & 0xc0000000) != 0)
                    throw new IllegalArgumentException("Reserved detail corner bits are nonzero");
                int bx=(short)words[offset],by=(short)(words[offset]>>>16),bz=(short)words[offset+1];
                // Decode only each axis's extrema. The decoder is monotone;
                // keep its float operation order even at signed-short limits.
                minX=Math.min(minX,bx+min4(a&1023,b&1023,c&1023,d&1023)/512f-0.5f);
                maxX=Math.max(maxX,bx+max4(a&1023,b&1023,c&1023,d&1023)/512f-0.5f);
                minY=Math.min(minY,by+min4((a>>>10)&1023,(b>>>10)&1023,(c>>>10)&1023,(d>>>10)&1023)/512f-0.5f);
                maxY=Math.max(maxY,by+max4((a>>>10)&1023,(b>>>10)&1023,(c>>>10)&1023,(d>>>10)&1023)/512f-0.5f);
                minZ=Math.min(minZ,bz+min4(a>>>20,b>>>20,c>>>20,d>>>20)/512f-0.5f);
                maxZ=Math.max(maxZ,bz+max4(a>>>20,b>>>20,c>>>20,d>>>20)/512f-0.5f);
            }else{
                // All normal positions share the exact Q4 scale. Reduce them
                // as integers across the mesh and convert only six results.
                int a=words[offset],b=words[offset+1],c=words[offset+2],d=words[offset+3],e=words[offset+4],f=words[offset+5];
                nx=Math.min(nx,min4(a&65535,b>>>16,d&65535,e>>>16));xx=Math.max(xx,max4(a&65535,b>>>16,d&65535,e>>>16));
                ny=Math.min(ny,min4(a>>>16,c&65535,d>>>16,f&65535));xy=Math.max(xy,max4(a>>>16,c&65535,d>>>16,f&65535));
                nz=Math.min(nz,min4(b&65535,c>>>16,e&65535,f>>>16));xz=Math.max(xz,max4(b&65535,c>>>16,e&65535,f>>>16));
            }
        }
        if(xx>=0){
            minX=Math.min(minX,nx/16f);minY=Math.min(minY,ny/16f);minZ=Math.min(minZ,nz/16f);
            maxX=Math.max(maxX,xx/16f);maxY=Math.max(maxY,xy/16f);maxZ=Math.max(maxZ,xz/16f);
        }
        return new Bounds(minX, minY, minZ, maxX, maxY, maxZ);
    }
    private static int min4(int a,int b,int c,int d){return Math.min(Math.min(a,b),Math.min(c,d));}
    private static int max4(int a,int b,int c,int d){return Math.max(Math.max(a,b),Math.max(c,d));}
    private static long hashWords(int[] words, String[] keys, int[] attributes) {
        long hash = 0xcbf29ce484222325L ^ words.length;
        for (int word : words) hash = (hash ^ Integer.toUnsignedLong(word)) * 0x100000001b3L;
        for (int quad = 0; quad < words.length / WORDS_PER_QUAD; quad++) {
            int base = quad * WORDS_PER_QUAD;
            if ((words[base + 6] & (DETAIL_FLAG|COARSE_LIGHT_FLAG)) == 0) continue;
            for (int corner = 0; corner < 4; corner++) {
                int color = attributes.length == 0 ? words[base + 7] : attributes[quad * CORNER_WORDS + corner];
                hash = (hash ^ Integer.toUnsignedLong(color)) * 0x100000001b3L;
            }
            int light = (words[base + 6] >>> 16) & 255;
            int lights = attributes.length == 0 ? light * 0x01010101 : attributes[quad * CORNER_WORDS + 4];
            hash = (hash ^ Integer.toUnsignedLong(lights)) * 0x100000001b3L;
        }
        for (String key : keys) {
            hash = (hash ^ key.length()) * 0x100000001b3L;
            for (int i = 0; i < key.length(); i++) hash = (hash ^ key.charAt(i)) * 0x100000001b3L;
        }
        hash = (hash ^ (hash >>> 33)) * 0xff51afd7ed558ccdL;
        hash = (hash ^ (hash >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return hash ^ (hash >>> 33);
    }
    /** Bounds include all four actual corners, including native insets and model overhangs. */
    public record Bounds(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        public Bounds {
            if (!Float.isFinite(minX) || !Float.isFinite(minY) || !Float.isFinite(minZ)
                    || !Float.isFinite(maxX) || !Float.isFinite(maxY) || !Float.isFinite(maxZ)
                    || minX > maxX || minY > maxY || minZ > maxZ) throw new IllegalArgumentException("Bounds must be finite and ordered");
        }
    }
}
