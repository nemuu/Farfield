package dev.farfield.lod.facts;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.io.BufferedOutputStream;
import java.io.DataInput;
import java.io.DataOutput;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Map;
import java.util.HexFormat;
import java.util.Objects;

/** Resource-independent source observations. All coordinates passed to sample accessors are section-local. */
public final class WorldSectionFacts {
    public static final int SECTION_SIZE=16, HALO=8, EXTENT=SECTION_SIZE+HALO*2;
    public static final int SAMPLE_COUNT=EXTENT*EXTENT*EXTENT;
    public static final int UNKNOWN=-1, MAX_PALETTE_ENTRIES=SAMPLE_COUNT;
    public static final int MAX_STRING_BYTES=4096, MAX_PALETTE_BYTES=2*1024*1024;
    private final LodNodeKey key;
    private final int dimensionMinY,dimensionHeight;
    private final boolean hasSky;
    private volatile String[] blockStates,biomes;
    private final int[] blockIds,biomeIds;
    private final byte[] blockLight,skyLight;
    private final FactPage[] pages;
    private final int[][] blockRemaps,biomeRemaps;
    private volatile String contentHash;

    public WorldSectionFacts(LodNodeKey key,int dimensionMinY,int dimensionHeight,boolean hasSky,
                             String[] blockStates,int[] blockIds,String[] biomes,int[] biomeIds,
                             byte[] blockLight,byte[] skyLight) {
        this.pages=null;this.blockRemaps=this.biomeRemaps=null;
        this.key=Objects.requireNonNull(key);
        validateDimension(dimensionMinY,dimensionHeight);
        if(key.level()!=0 || key.originBlockY()<dimensionMinY
                || (long)key.originBlockY()+SECTION_SIZE>(long)dimensionMinY+dimensionHeight)
            throw new IllegalArgumentException("Facts must name an L0 section inside the dimension");
        this.dimensionMinY=dimensionMinY;this.dimensionHeight=dimensionHeight;this.hasSky=hasSky;
        this.blockStates=validatedPalette(blockStates,false);this.biomes=validatedPalette(biomes,true);
        this.blockIds=validatedIds(blockIds,this.blockStates.length);this.biomeIds=validatedIds(biomeIds,this.biomes.length);
        this.blockLight=validatedLights(blockLight);this.skyLight=validatedLights(skyLight);
    }

    /** Canonical palette order remains byte-for-byte compatible with the legacy assembler. */
    public static WorldSectionFacts fromPages(LodNodeKey key,int minY,int height,boolean sky,FactPage[] pages) {
        return new WorldSectionFacts(key,minY,height,sky,pages,null,null);
    }
    private WorldSectionFacts(LodNodeKey key,int minY,int height,boolean sky,FactPage[] input,String[] states,String[] biomes) {
        validateDimension(minY,height);this.key=Objects.requireNonNull(key);
        if(key.level()!=0||key.originBlockY()<minY||(long)key.originBlockY()+16>(long)minY+height||input.length!=8)
            throw new IllegalArgumentException("Invalid paged neighborhood");
        dimensionMinY=minY;dimensionHeight=height;hasSky=sky;pages=input.clone();
        blockIds=biomeIds=null;blockLight=skyLight=null;blockRemaps=new int[8][];biomeRemaps=new int[8][];
        for(var page:pages)Objects.requireNonNull(page);
        if(states!=null||biomes!=null){
            allocateRemaps();this.biomes=palette(true,biomes);this.blockStates=palette(false,states);
        }
    }
    private void allocateRemaps(){
        for(int i=0;i<8;i++){
            blockRemaps[i]=new int[pages[i].states().length];biomeRemaps[i]=new int[pages[i].biomes().length];
            java.util.Arrays.fill(blockRemaps[i],-2);java.util.Arrays.fill(biomeRemaps[i],-2);
        }
    }
    private void ensurePalettes(){
        if(blockStates==null)synchronized(this){
            if(blockStates==null){allocateRemaps();var blocks=palette(false,null);this.biomes=palette(true,null);this.blockStates=blocks;}
        }
    }
    public boolean hasCanonicalPalettes(){return blockStates!=null;}
    /** Preparation needs names, not neighborhood IDs. Duplicates across pages are allowed. */
    public Iterable<String> blockKeys(){return sourceKeys(false);}
    public Iterable<String> biomeKeys(){return sourceKeys(true);}
    private Iterable<String> sourceKeys(boolean biome){
        if(pages==null)return java.util.Arrays.asList(biome?biomes:blockStates);
        return ()->new java.util.Iterator<String>(){
            int page,id=-1;String next=biome?"minecraft:plains":"minecraft:air";
            private void advance(){
                next=null;
                while(page<8){
                    var names=biome?pages[page].biomes():pages[page].states();
                    if(++id>=names.length){page++;id=-1;continue;}
                    if(pages[page].firstUse(biome,id)>=0){next=names[id];return;}
                }
            }
            public boolean hasNext(){return next!=null;}
            public String next(){if(next==null)throw new java.util.NoSuchElementException();var value=next;advance();return value;}
        };
    }
    /** Direct numeric view of shared pages, independent of canonical per-neighborhood palettes. */
    public MappedView mappedView(NumericFactRegistry registry){return new MappedView(registry);}
    public final class MappedView {
        private final NumericFactRegistry.Binding[] bindings;
        private MappedView(NumericFactRegistry registry){
            bindings=new NumericFactRegistry.Binding[pages==null?1:8];
            if(pages==null)bindings[0]=registry.bind(blockStates,biomes);
            else for(int i=0;i<8;i++)bindings[i]=registry.bind(pages[i]);
        }
        public long sample(int x,int y,int z){
            int at=index(x,y,z);
            if(pages!=null){int pi=pageIndex(at);return pages[pi].bakeSample(localIndex(at),bindings[pi]);}
            var binding=bindings[0];int block=blockIds[at],biome=biomeIds[at];
            return NumericFactRegistry.sample(block<0?-1:binding.blocks[block],biome<0?-1:binding.biomes[biome],Math.max(0,blockLight[at])|Math.max(0,skyLight[at])<<4);
        }
        public void copyRow(int x,int y,int z,int count,long[] output,int offset){
            if(count<1||count>EXTENT)throw new IllegalArgumentException("Invalid row length");
            int from=index(x,y,z);index(x+count-1,y,z);Objects.checkFromIndexSize(offset,count,output.length);
            if(pages==null){for(int i=0;i<count;i++)output[offset+i]=sample(x+i,y,z);return;}
            for(int copied=0;copied<count;){
                int at=from+copied,pi=pageIndex(at),local=localIndex(at),length=Math.min(count-copied,16-(local&15));
                var binding=bindings[pi];pages[pi].copyBakeRow(local,length,binding.blocks,binding.biomes,output,offset+copied);copied+=length;
            }
        }
    }

    private String[] palette(boolean biome,String[] original) {
        var mapping=new java.util.LinkedHashMap<String,Integer>();
        if(original==null)mapping.put(biome?"minecraft:plains":"minecraft:air",0);
        else for(String value:validatedPalette(original,biome))mapping.put(value,mapping.size());
        int[][] remaps=biome?biomeRemaps:blockRemaps;
        // Pages are immutable and shared by neighboring facts. Their first use
        // indices preserve the legacy global sample order without rescanning
        // all 32768 cells for each block and biome palette on every decode.
        if(original==null){
            var firstUse=new HashMap<String,Integer>();
            for(int pi=0;pi<pages.length;pi++){
                var page=pages[pi];var names=biome?page.biomes():page.states();
                for(int id=0;id<names.length;id++){
                    int local=page.firstUse(biome,id);if(local<0)continue;
                    int x=(local&15)+(pi&1)*16,z=((local>>>4)&15)+((pi>>>1)&1)*16,y=(local>>>8)+(pi>>>2)*16;
                    firstUse.merge(names[id],x+z*32+y*1024,Math::min);
                }
            }
            firstUse.entrySet().stream().sorted(Map.Entry.comparingByValue()).forEach(e->mapping.computeIfAbsent(e.getKey(),k->mapping.size()));
        }
        for(int pi=0;pi<pages.length;pi++){
            var page=pages[pi];var names=biome?page.biomes():page.states();
            for(int id=0;id<names.length;id++){
                if(page.firstUse(biome,id)<0)continue;
                Integer known=mapping.get(names[id]);if(known==null)throw new IllegalArgumentException("Missing neighborhood mapping");
                remaps[pi][id]=known;
            }
        }
        return mapping.keySet().toArray(String[]::new);
    }
    private static int pageIndex(int i){return ((i>>>4)&1)|((i>>>8)&2)|((i>>>12)&4);}
    private static int localIndex(int i){return (i&15)|((i>>>1)&240)|((i>>>2)&3840);}
    private int id(int i,boolean biome){
        if(pages==null)return (biome?biomeIds:blockIds)[i];
        ensurePalettes();int pi=pageIndex(i),local=biome?pages[pi].biomeId(localIndex(i)):pages[pi].blockId(localIndex(i));
        return local<0?-1:(biome?biomeRemaps:blockRemaps)[pi][local];
    }
    private int light(int i,boolean sky){if(pages==null)return (sky?skyLight:blockLight)[i];var p=pages[pageIndex(i)];return sky?p.skyLightAt(localIndex(i)):p.blockLightAt(localIndex(i));}
    private int[] expandedIds(boolean biome){int[] out=new int[SAMPLE_COUNT];for(int i=0;i<out.length;i++)out[i]=id(i,biome);return out;}
    private byte[] expandedLights(boolean sky){byte[] out=new byte[SAMPLE_COUNT];for(int i=0;i<out.length;i++)out[i]=(byte)light(i,sky);return out;}
    /**
     * Copy consecutive X samples for baking without exporting or expanding a page.
     * NumericFactRegistry.sample defines the transient layout. Unknown light is zero. Dimension
     * and missing-neighbor policies remain the bake caller's responsibility.
     */
    public void copyBakeRow(int x,int y,int z,int count,long[] output,int offset){
        if(count<1||count>EXTENT)throw new IllegalArgumentException("Invalid bake row length");
        int from=index(x,y,z);index(x+count-1,y,z);
        Objects.checkFromIndexSize(offset,count,output.length);
        if(pages==null){
            for(int j=0;j<count;j++){
                int at=from+j,block=blockIds[at],biome=biomeIds[at];
                int light=Math.max(0,blockLight[at])|Math.max(0,skyLight[at])<<4;
                output[offset+j]=NumericFactRegistry.sample(block,biome,light);
            }
        }else{
            ensurePalettes();
            for(int copied=0;copied<count;){
                int at=from+copied,pi=pageIndex(at),local=localIndex(at),length=Math.min(count-copied,16-(local&15));
                pages[pi].copyBakeRow(local,length,blockRemaps[pi],biomeRemaps[pi],output,offset+copied);
                copied+=length;
            }
        }
    }
    public boolean paged(){return pages!=null;}
    public FactPage[] pages(){return asPaged().pages.clone();}
    public long pageBytes(){
        if(pages==null)return 0;long bytes=0;var unique=new java.util.IdentityHashMap<FactPage,Boolean>();
        for(int i=0;i<8;i++){bytes+=64L+4L*(pages[i].states().length+pages[i].biomes().length);if(unique.put(pages[i],true)==null)bytes+=pages[i].estimatedBytes();}return bytes;
    }
    public WorldSectionFacts asPaged(){
        if(pages!=null)return this;
        var result=new FactPage[8];
        for(int p=0;p<8;p++){
            int[] b=new int[4096],m=new int[4096];byte[] bl=new byte[4096],sl=new byte[4096];
            for(int j=0;j<4096;j++) {int x=(j&15)+(p&1)*16,z=((j>>>4)&15)+((p>>>1)&1)*16,y=(j>>>8)+(p>>>2)*16;
                int i=x+z*32+y*1024;b[j]=blockIds[i];m[j]=biomeIds[i];bl[j]=blockLight[i];sl[j]=skyLight[i];}
            // Rebuild page-local palettes so identical pages are independent of their center's palette.
            var bs=new java.util.LinkedHashMap<String,Integer>();var ms=new java.util.LinkedHashMap<String,Integer>();
            bs.put("minecraft:air",0);ms.put("minecraft:plains",0);
            for(int j=0;j<4096;j++){if(b[j]>=0)b[j]=bs.computeIfAbsent(blockStates[b[j]],v->bs.size());if(m[j]>=0)m[j]=ms.computeIfAbsent(biomes[m[j]],v->ms.size());}
            result[p]=new FactPage(bs.keySet().toArray(String[]::new),b,ms.keySet().toArray(String[]::new),m,bl,sl);
        }
        var resultFacts=new WorldSectionFacts(key,dimensionMinY,dimensionHeight,hasSky,result,blockStates,biomes);resultFacts.contentHash=contentHash;return resultFacts;
    }
    void writePageManifest(DataOutput out,MappingWriter mappings)throws IOException{
        ensurePalettes();
        if(pages==null)throw new IllegalStateException("Expected shared pages");
        writeHeader(out);writeMappedPalette(out,blockStates,false,mappings);writeMappedPalette(out,biomes,true,mappings);
        for(var page:pages)out.write(HexFormat.of().parseHex(page.contentHash()));
    }
    @FunctionalInterface interface PageReader {FactPage read(String hash)throws IOException;}
    static WorldSectionFacts readPageManifest(DataInput in,MappingReader mappings,PageReader reader)throws IOException{
        var key=new LodNodeKey(0,in.readInt(),in.readInt(),in.readInt());int minY=in.readInt(),height=in.readInt();
        int sky=in.readUnsignedByte(),halo=in.readUnsignedByte();if(sky>1||halo!=HALO)throw new IOException("Invalid page neighborhood");
        String[] states=readMappedPalette(in,false,mappings),biomes=readMappedPalette(in,true,mappings);FactPage[] pages=new FactPage[8];
        for(int i=0;i<8;i++){byte[] hash=new byte[32];in.readFully(hash);pages[i]=reader.read(HexFormat.of().formatHex(hash));}
        return new WorldSectionFacts(key,minY,height,sky==1,pages,states,biomes);
    }

    static void validateDimension(int minY,int height) {
        if(height<16||height>4096||minY%16!=0||height%16!=0
                || (long)minY+height>(long)Integer.MAX_VALUE+1)
            throw new IllegalArgumentException("Unsupported facts dimension bounds");
    }
    static String[] validatedPalette(String[] values,boolean biome) {
        Objects.requireNonNull(values);if(values.length<1||values.length>MAX_PALETTE_ENTRIES)
            throw new IllegalArgumentException("Invalid facts palette size");
        String[] result=values.clone();long bytes=0;var unique=new HashSet<String>();
        for(String value:result){
            if(value==null||value.isBlank()||!unique.add(value)||value.length()>MAX_STRING_BYTES
                    ||!StandardCharsets.UTF_8.newEncoder().canEncode(value))
                throw new IllegalArgumentException("Invalid facts palette entry");
            for(int i=0;i<value.length();i++)if(Character.isISOControl(value.charAt(i)))
                throw new IllegalArgumentException("Control character in facts key");
            int bracket=value.indexOf('[');String identifier=bracket<0?value:value.substring(0,bracket);
            if(!identifier.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")
                    ||biome&&bracket>=0||bracket>=0&&(!value.endsWith("]")||value.indexOf('[',bracket+1)>=0))
                throw new IllegalArgumentException("Invalid facts registry key");
            int size=value.getBytes(StandardCharsets.UTF_8).length;bytes+=size;
            if(size>MAX_STRING_BYTES||bytes>MAX_PALETTE_BYTES)throw new IllegalArgumentException("Facts palette byte limit exceeded");
        }
        return result;
    }
    private static int[] validatedIds(int[] values,int size){
        Objects.requireNonNull(values);if(values.length!=SAMPLE_COUNT)throw new IllegalArgumentException("Incorrect facts sample count");
        int[] copy=values.clone();for(int value:copy)if(value<UNKNOWN||value>=size)throw new IllegalArgumentException("Invalid facts palette index");return copy;
    }
    private static byte[] validatedLights(byte[] values){
        Objects.requireNonNull(values);if(values.length!=SAMPLE_COUNT)throw new IllegalArgumentException("Incorrect facts light count");
        byte[] copy=values.clone();for(byte value:copy)if(value<UNKNOWN||value>15)throw new IllegalArgumentException("Invalid raw light value");return copy;
    }
    public static int index(int x,int y,int z){
        if(x < -HALO||x>=SECTION_SIZE+HALO||y < -HALO||y>=SECTION_SIZE+HALO||z < -HALO||z>=SECTION_SIZE+HALO)
            throw new IndexOutOfBoundsException("Facts sample is outside its captured halo");
        return x+HALO+(z+HALO)*EXTENT+(y+HALO)*EXTENT*EXTENT;
    }
    public LodNodeKey key(){return key;}
    public int dimensionMinY(){return dimensionMinY;}
    public int dimensionHeight(){return dimensionHeight;}
    public boolean hasSky(){return hasSky;}
    public String[] blockStates(){ensurePalettes();return blockStates.clone();}
    public int[] blockIds(){return blockIds==null?expandedIds(false):blockIds.clone();}
    public String[] biomes(){ensurePalettes();return biomes.clone();}
    public int[] biomeIds(){return biomeIds==null?expandedIds(true):biomeIds.clone();}
    public byte[] blockLight(){return blockLight==null?expandedLights(false):blockLight.clone();}
    public byte[] skyLight(){return skyLight==null?expandedLights(true):skyLight.clone();}
    public boolean known(int x,int y,int z){int at=index(x,y,z);return pages==null?blockIds[at]>=0:pages[pageIndex(at)].blockId(localIndex(at))>=0;}
    /** Index into blockStates(), or UNKNOWN. Does not allocate or expose mutable storage. */
    public int blockIdAt(int x,int y,int z){return id(index(x,y,z),false);}
    public String blockStateAt(int x,int y,int z){int at=index(x,y,z);if(pages!=null)return pages[pageIndex(at)].blockAt(localIndex(at));int id=blockIds[at];return id<0?null:blockStates[id];}
    /** Only explicit vanilla air in every core cell proves emptiness; unknown halo cells are irrelevant. */
    public boolean hasKnownAirCore(){
        if(pages!=null){
            for(int y=0;y<16;y++)for(int z=0;z<16;z++)for(int x=0;x<16;x++){
                String name=blockStateAt(x,y,z);
                if(!"minecraft:air".equals(name)&&!"minecraft:cave_air".equals(name)&&!"minecraft:void_air".equals(name))return false;
            }
            return true;
        }
        int air=-2,cave=-2,voidAir=-2;
        for(int i=0;i<blockStates.length;i++)switch(blockStates[i]){
            case "minecraft:air"->air=i;
            case "minecraft:cave_air"->cave=i;
            case "minecraft:void_air"->voidAir=i;
            default->{}
        }
        for(int y=0;y<16;y++)for(int z=0;z<16;z++)for(int x=0;x<16;x++){
            int value=blockIdAt(x,y,z);if(value!=air&&value!=cave&&value!=voidAir)return false;
        }
        return true;
    }
    public int biomeIdAt(int x,int y,int z){return id(index(x,y,z),true);}
    public String biomeAt(int x,int y,int z){int at=index(x,y,z);if(pages!=null)return pages[pageIndex(at)].biomeAt(localIndex(at));int id=biomeIds[at];return id<0?null:biomes[id];}
    public int blockLightAt(int x,int y,int z){return light(index(x,y,z),false);}
    public int skyLightAt(int x,int y,int z){return light(index(x,y,z),true);}
    /** The immutable snapshot is cheap to publish; storage computes its identity on first use. */
    /** Storage only: the stored hash of a (key, revision) whose decoded content was already verified against it. */
    void assumeContentHash(String hash){if(contentHash==null)contentHash=hash;}
    public String contentHash(){
        String value=contentHash;
        if(value==null)synchronized(this){
            value=contentHash;
            if(value==null)contentHash=value=hash();
        }
        return value;
    }
    public long estimatedBytes(){
        long bytes=512L+(pages==null?SAMPLE_COUNT*10L:pageBytes());
        if(pages!=null){
            for(var page:pages)for(String[] palette:new String[][]{page.states(),page.biomes()}){
                bytes+=24L+palette.length*8L;for(String value:palette)bytes+=64L+value.length()*2L;
            }
        }else for(String[] palette:new String[][]{blockStates,biomes}){bytes+=24L+palette.length*8L;for(String value:palette)bytes+=64L+value.length()*2L;}
        return bytes;
    }
    private String hash(){
        try{
            var digest=MessageDigest.getInstance("SHA-256");
            try(var output=new DataOutputStream(new BufferedOutputStream(
                    new DigestOutputStream(OutputStream.nullOutputStream(),digest),8192))){writeTo(output);}
            return HexFormat.of().formatHex(digest.digest());
        }catch(NoSuchAlgorithmException|IOException impossible){throw new IllegalStateException(impossible);}
    }
    /** Streaming compact hash input: no full serialized snapshot is materialized by hash(). */
    void writeTo(DataOutput out)throws IOException{
        ensurePalettes();
        writeHeader(out);writePalette(out,blockStates);writePalette(out,biomes);writeSamples(out);
    }
    @FunctionalInterface interface MappingWriter { int id(boolean biome,String value)throws IOException; }
    @FunctionalInterface interface MappingReader { String value(boolean biome,int id)throws IOException; }
    void writeMapped(DataOutput out,MappingWriter mappings)throws IOException{
        ensurePalettes();
        writeHeader(out);writeMappedPalette(out,blockStates,false,mappings);writeMappedPalette(out,biomes,true,mappings);writeSamples(out);
    }
    private void writeHeader(DataOutput out)throws IOException{
        out.writeInt(key.x());out.writeInt(key.y());out.writeInt(key.z());out.writeInt(dimensionMinY);out.writeInt(dimensionHeight);
        out.writeBoolean(hasSky);out.writeByte(HALO);
    }
    private void writeSamples(DataOutput out)throws IOException{
        // Bounded scratch, reused across all four streams. Bulk writes avoid a virtual
        // DataOutput/stream call for every packed byte without materializing a snapshot.
        byte[] packed=new byte[SAMPLE_COUNT/8+SAMPLE_COUNT/2];
        writeIds(out,false,blockStates.length,packed);writeIds(out,true,biomes.length,packed);
        writeLights(out,false,packed);writeLights(out,true,packed);
    }
    static void writePalette(DataOutput out,String[] palette)throws IOException{
        writeVarInt(out,palette.length);for(String entry:palette){byte[] bytes=entry.getBytes(StandardCharsets.UTF_8);writeVarInt(out,bytes.length);out.write(bytes);}
    }
    static WorldSectionFacts readFrom(DataInput in)throws IOException{
        return read(in,null);
    }
    static WorldSectionFacts readMapped(DataInput in,MappingReader mappings)throws IOException{return read(in,Objects.requireNonNull(mappings));}
    private static WorldSectionFacts read(DataInput in,MappingReader mappings)throws IOException{
        var key=new LodNodeKey(0,in.readInt(),in.readInt(),in.readInt());int minY=in.readInt(),height=in.readInt();
        int sky=in.readUnsignedByte(),halo=in.readUnsignedByte();if(sky>1||halo!=HALO)throw new IOException("Unsupported facts sampling layout");
        String[] states=mappings==null?readPalette(in):readMappedPalette(in,false,mappings);
        String[] biomes=mappings==null?readPalette(in):readMappedPalette(in,true,mappings);
        int[] ids=readIds(in,states.length),biomeIds=readIds(in,biomes.length);
        byte[] blockLight=readLights(in),skyLight=readLights(in);
        return new WorldSectionFacts(key,minY,height,sky==1,states,ids,biomes,biomeIds,blockLight,skyLight);
    }
    static String[] readPalette(DataInput in)throws IOException{
        int count=paletteCount(in);
        String[] values=new String[count];long total=0;
        for(int i=0;i<count;i++){
            int size=readVarInt(in);total+=size;if(size<1||size>MAX_STRING_BYTES||total>MAX_PALETTE_BYTES)throw new IOException("Facts palette exceeds byte limit");
            byte[] bytes=new byte[size];in.readFully(bytes);
            try{values[i]=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();}
            catch(CharacterCodingException invalid){throw new IOException("Invalid facts UTF-8",invalid);}
        }
        return values;
    }
    static void writeMappedPalette(DataOutput out,String[] values,boolean biome,MappingWriter mappings)throws IOException{
        writeVarInt(out,values.length);for(String value:values){int id=mappings.id(biome,value);if(id<1)throw new IOException("Invalid global mapping ID");writeVarInt(out,id);}
    }
    static String[] readMappedPalette(DataInput in,boolean biome,MappingReader mappings)throws IOException{
        String[] values=new String[paletteCount(in)];long bytes=0;
        for(int i=0;i<values.length;i++){
            int id=readVarInt(in);if(id<1)throw new IOException("Invalid global mapping ID");values[i]=mappings.value(biome,id);
            if(values[i]==null)throw new IOException("Missing global mapping "+id);bytes+=values[i].getBytes(StandardCharsets.UTF_8).length;
            if(bytes>MAX_PALETTE_BYTES)throw new IOException("Facts palette byte limit exceeded");
        }
        return values;
    }
    private static int paletteCount(DataInput in)throws IOException{int count=readVarInt(in);if(count<1||count>MAX_PALETTE_ENTRIES)throw new IOException("Invalid facts palette size");return count;}
    private void writeIds(DataOutput out,boolean biome,int paletteSize,byte[] packed)throws IOException{
        int bits=32-Integer.numberOfLeadingZeros(paletteSize);out.writeByte(bits);
        if(pages!=null){
            int used=0,rowBytes=bits*2;int[][] remaps=biome?biomeRemaps:blockRemaps;
            // Keep the legacy global X/Z/Y order while resolving a page and its
            // palette once per contiguous row, not for each of 32768 samples.
            for(int y=0;y<32;y++)for(int z=0;z<32;z++)for(int half=0;half<2;half++){
                if(used+rowBytes>packed.length){out.write(packed,0,used);used=0;}
                int pi=(y>>>4)*4+(z>>>4)*2+half,local=(y&15)*256+(z&15)*16;
                pages[pi].packIdRow(biome,local,remaps[pi],bits,packed,used);used+=rowBytes;
            }
            if(used!=0)out.write(packed,0,used);return;
        }
        int[] values=biome?biomeIds:blockIds;
        long buffer=0;int available=0,used=0;
        for(int i=0;i<SAMPLE_COUNT;i++){buffer|=(long)(values[i]+1)<<available;available+=bits;
            while(available>=8){packed[used++]=(byte)buffer;buffer>>>=8;available-=8;
                if(used==packed.length){out.write(packed,0,used);used=0;}}}
        if(available!=0)packed[used++]=(byte)buffer;
        if(used!=0)out.write(packed,0,used);
    }
    private static int[] readIds(DataInput in,int paletteSize)throws IOException{
        int bits=in.readUnsignedByte();if(bits!=32-Integer.numberOfLeadingZeros(paletteSize))throw new IOException("Invalid facts palette bit width");
        int[] result=new int[SAMPLE_COUNT];int available=0,mask=(1<<bits)-1;long buffer=0;
        for(int i=0;i<result.length;i++){
            while(available<bits){buffer|=(long)in.readUnsignedByte()<<available;available+=8;}
            int id=(int)buffer&mask;if(id>paletteSize)throw new IOException("Facts palette index out of bounds");result[i]=id-1;buffer>>>=bits;available-=bits;
        }
        if(buffer!=0)throw new IOException("Nonzero palette padding");return result;
    }
    /** Unknown needs a separate bitmap: nibble 0 must remain distinguishable from absent light. */
    private void writeLights(DataOutput out,boolean sky,byte[] packed)throws IOException{
        int nibbleBase=SAMPLE_COUNT/8;
        if(pages!=null){
            int row=0;
            for(int y=0;y<32;y++)for(int z=0;z<32;z++)for(int half=0;half<2;half++,row++){
                int pi=(y>>>4)*4+(z>>>4)*2+half,local=(y&15)*256+(z&15)*16;
                pages[pi].packLightRow(sky,local,packed,row*2,nibbleBase+row*8);
            }
            out.write(packed,0,nibbleBase+SAMPLE_COUNT/2);return;
        }
        byte[] values=sky?skyLight:blockLight;
        for(int base=0;base<SAMPLE_COUNT;base+=8){
            int known=0;
            for(int bit=0;bit<8;bit+=2){
                int a=values[base+bit],b=values[base+bit+1];
                if(a!=UNKNOWN)known|=1<<bit;
                if(b!=UNKNOWN)known|=2<<bit;
                packed[nibbleBase+((base+bit)>>>1)]=(byte)(Math.max(0,a)|Math.max(0,b)<<4);
            }
            packed[base>>>3]=(byte)known;
        }
        out.write(packed,0,nibbleBase+SAMPLE_COUNT/2);
    }
    private static byte[] readLights(DataInput in)throws IOException{
        byte[] known=new byte[SAMPLE_COUNT/8],values=new byte[SAMPLE_COUNT];in.readFully(known);
        for(int base=0;base<SAMPLE_COUNT;base+=2){int packed=in.readUnsignedByte();
            for(int offset=0;offset<2;offset++){int i=base+offset,value=(packed>>>(offset*4))&15;boolean present=(known[i>>>3]&(1<<(i&7)))!=0;
                if(!present&&value!=0)throw new IOException("Nonzero unknown light nibble");values[i]=(byte)(present?value:UNKNOWN);}}
        return values;
    }
    private static void writeVarInt(DataOutput out,int value)throws IOException{
        if(value<0)throw new IOException("Negative unsigned value");while((value&~127)!=0){out.writeByte((value&127)|128);value>>>=7;}out.writeByte(value);
    }
    private static int readVarInt(DataInput in)throws IOException{
        int result=0;for(int shift=0;shift<35;shift+=7){int part=in.readUnsignedByte();
            if(shift==28&&(part&0xf8)!=0)throw new IOException("Facts varint overflow");result|=(part&127)<<shift;
            if((part&128)==0){if(shift>0&&part==0)throw new IOException("Noncanonical facts varint");return result;}}
        throw new IOException("Facts varint overflow");
    }
}
