package dev.farfield.lod.facts;

import dev.farfield.lod.facts.WorldSectionFacts;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Objects;

/** Owned immutable input for a background facts assembler. It retains no Minecraft objects. */
public class CapturedNeighborhood {
    public static final int NOISE_EXTENT = WorldSectionFacts.EXTENT / 4 + 2;
    private final LodNodeKey key;
    private final int minY, height;
    private final boolean hasSky;
    private final long biomeSeed;
    private final BlockSection[] blocks;
    private final LightSection[] blockLight, skyLight;
    private final String[] noiseBiomes;
    private final long estimatedBytes;
    private final FactsAssembler.PageBatch pageBatch;

    public CapturedNeighborhood(LodNodeKey key, int minY, int height, boolean hasSky, long biomeSeed,
                         BlockSection[] blocks, LightSection[] blockLight, LightSection[] skyLight, String[] noiseBiomes) {
        this(key,minY,height,hasSky,biomeSeed,blocks,blockLight,skyLight,noiseBiomes,new FactsAssembler.PageBatch());
    }
    public CapturedNeighborhood(LodNodeKey key,int minY,int height,boolean hasSky,long biomeSeed,
                         BlockSection[] blocks,LightSection[] blockLight,LightSection[] skyLight,String[] noiseBiomes,FactsAssembler.PageBatch pageBatch) {
        this.pageBatch=pageBatch;
        if (key.level() != 0 || blocks.length != 27 || blockLight.length != 27 || skyLight.length != 27
                || noiseBiomes.length != NOISE_EXTENT * NOISE_EXTENT * NOISE_EXTENT)
            throw new IllegalArgumentException("Invalid captured neighborhood layout");
        this.key = key; this.minY = minY; this.height = height; this.hasSky = hasSky; this.biomeSeed = biomeSeed;
        this.blocks = blocks.clone(); this.blockLight = blockLight.clone(); this.skyLight = skyLight.clone();
        this.noiseBiomes = noiseBiomes.clone();
        long bytes = 256 + 27L * 24 + noiseBiomes.length * 8L;
        var counted = new IdentityHashMap<Object, Boolean>();
        for (var section : blocks) if (section != null && counted.put(section, true) == null) bytes += section.estimatedBytes();
        for (var layers : new LightSection[][]{blockLight, skyLight}) for (var layer : layers)
            if (layer != null && counted.put(layer, true) == null) bytes += layer.estimatedBytes();
        for (var biome : noiseBiomes) if (biome != null && counted.put(biome, true) == null) bytes += 64L + biome.length() * 2L;
        estimatedBytes = bytes;
    }

    protected CapturedNeighborhood(CapturedNeighborhood source) {
        key=source.key;minY=source.minY;height=source.height;hasSky=source.hasSky;biomeSeed=source.biomeSeed;
        blocks=source.blocks;blockLight=source.blockLight;skyLight=source.skyLight;noiseBiomes=source.noiseBiomes;
        estimatedBytes=source.estimatedBytes;pageBatch=source.pageBatch;
    }

    public LodNodeKey key() { return key; }
    /** Conservatively counts section data once per snapshot even when a batch shares it. */
    public long estimatedBytes() { return estimatedBytes; }

    /** Exact copied inputs, including absent neighbors, light layout and biome seed. No live world reads. */
    public String fingerprint() {
        try {
            var digest=java.security.MessageDigest.getInstance("SHA-256");
            try(var out=new java.io.DataOutputStream(new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(),digest))){
                out.writeInt(key.x());out.writeInt(key.y());out.writeInt(key.z());out.writeInt(minY);out.writeInt(height);
                out.writeBoolean(hasSky);out.writeLong(biomeSeed);
                for(var block:blocks){
                    out.writeBoolean(block!=null);if(block==null)continue;
                    out.writeInt(block.bits);out.writeInt(block.palette.length);for(var name:block.palette)out.writeUTF(name);
                    out.writeInt(block.storage.length);for(long word:block.storage)out.writeLong(word);
                    out.writeInt(block.globalIds==null?-1:block.globalIds.length);
                    if(block.globalIds!=null)for(int id:block.globalIds)out.writeInt(id);
                }
                for(var layers:new LightSection[][]{blockLight,skyLight})for(var layer:layers){
                    out.writeBoolean(layer!=null);if(layer==null)continue;
                    out.writeInt(layer.constant);out.writeBoolean(layer.column);out.writeInt(layer.values==null?-1:layer.values.length);
                    if(layer.values!=null)out.write(layer.values);
                }
                for(var biome:noiseBiomes){out.writeBoolean(biome!=null);if(biome!=null)out.writeUTF(biome);}
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        }catch(java.security.NoSuchAlgorithmException|java.io.IOException failure){throw new IllegalStateException("Cannot fingerprint copied capture",failure);}
    }

    public WorldSectionFacts assemble() {
        return FactsAssembler.assemblePages(key,minY,height,hasSky,sources(),pageBatch);
    }
    /** Each page receives fresh palette remaps while the immutable biome offset table is shared. */
    public java.util.function.Supplier<FactsAssembler.Source> sources() {
        // A page-cache hit never asks for a source. Defer the seeded zoom table
        // and uniform-biome scan until the first miss, then share one immutable table.
        return new java.util.function.Supplier<>() {
            private boolean initialized;private BiomeZoomSampler zoom;
            @Override public synchronized FactsAssembler.Source get(){
                if(!initialized){
                    int originX=key.x()*16,originY=key.originBlockY(),originZ=key.z()*16;
                    int quartMinX=(originX-WorldSectionFacts.HALO-2)>>2;
                    int quartMinY=(originY-WorldSectionFacts.HALO-2)>>2;
                    int quartMinZ=(originZ-WorldSectionFacts.HALO-2)>>2;
                    boolean uniform=true;
                    for(int i=1;i<noiseBiomes.length;i++)if(!Objects.equals(noiseBiomes[0],noiseBiomes[i])){uniform=false;break;}
                    zoom=uniform?null:new BiomeZoomSampler(biomeSeed,quartMinX,quartMinY,quartMinZ,NOISE_EXTENT);
                    initialized=true;
                }
                return source(zoom);
            }
        };
    }

    private FactsAssembler.Source source(BiomeZoomSampler zoom) {
        int originX = key.x() * 16, originY = key.originBlockY(), originZ = key.z() * 16;
        return new FactsAssembler.Source() {
            private final int[][] blockRemaps=new int[27][];
            private final int[] biomeRemap=new int[zoom==null?1:noiseBiomes.length];
            // Per quart cell: 1 when its 8 corner biomes are equal (any selected corner maps to the same biome), 2 when not.
            private final byte[] uniformCorners=zoom==null?null:new byte[zoom.cells()];
            // Per section, the last packed value and its palette index: neighboring samples repeat blocks.
            private final int[] lastRaw=new int[27],lastIndex=new int[27];
            { Arrays.fill(biomeRemap,-2); Arrays.fill(lastRaw,-1); }
            private int section(int x, int y, int z) {
                return ((x - originX + 16) >> 4) + ((z - originZ + 16) >> 4) * 3 + ((y - originY + 16) >> 4) * 9;
            }
            @Override public String blockState(int x, int y, int z) {
                var source = blocks[section(x, y, z)];
                return source == null ? null : source.state(x & 15, y & 15, z & 15);
            }
            @Override public String biome(int x, int y, int z) { return noiseBiomes[zoom==null?0:zoom.index(x, y, z)]; }
            @Override public int blockId(int x,int y,int z,FactsAssembler.Palette palette) {
                int section=section(x,y,z);var source=blocks[section];if(source==null)return -1;
                int[] mapping=blockRemaps[section];
                if(mapping==null){mapping=new int[source.palette.length];Arrays.fill(mapping,-1);blockRemaps[section]=mapping;}
                int raw=source.raw(x&15,y&15,z&15),id;
                if(raw==lastRaw[section])id=lastIndex[section];
                else{id=source.paletteIndex(raw);lastRaw[section]=raw;lastIndex[section]=id;}
                int mapped=mapping[id];
                if(mapped<0)mapping[id]=mapped=palette.id(source.palette[id]);
                return mapped;
            }
            @Override public int biomeId(int x,int y,int z,FactsAssembler.Palette palette) {
                int index;
                if(zoom==null)index=0;
                else{
                    int base=zoom.baseIndex(x,y,z);
                    if(base<0)index=zoom.index(x,y,z);
                    else{
                        byte uniform=uniformCorners[base];
                        if(uniform==0)uniformCorners[base]=uniform=zoom.cornersEqual(base,noiseBiomes)?(byte)1:(byte)2;
                        index=uniform==1?base:zoom.index(x,y,z);
                    }
                }
                int mapped=biomeRemap[index];
                if(mapped==-2)biomeRemap[index]=mapped=palette.id(noiseBiomes[index]);
                return mapped;
            }
            @Override public int light(int x, int y, int z, boolean sky) {
                var source = (sky ? skyLight : blockLight)[section(x, y, z)];
                return source == null ? -1 : source.value(x & 15, y & 15, z & 15);
            }
        };
    }

    /** Native padded-long packing; global IDs are resolved through a copied sparse string table. */
    public static final class BlockSection {
        private final int bits;
        private final String[] palette;
        private final long[] storage;
        private final int[] globalIds;
        public BlockSection(int bits, String[] palette, long[] storage, int[] globalIds) {
            if (bits < 0 || bits > 31 || palette.length < 1 || bits == 0 && palette.length != 1)
                throw new IllegalArgumentException("Invalid block snapshot palette");
            int expected = bits == 0 ? 0 : (4096 + 64 / bits - 1) / (64 / bits);
            if (storage.length != expected || globalIds != null && globalIds.length != palette.length)
                throw new IllegalArgumentException("Invalid block snapshot storage");
            for (String state : palette) Objects.requireNonNull(state);
            if (globalIds != null) for (int i = 1; i < globalIds.length; i++)
                if (globalIds[i - 1] >= globalIds[i]) throw new IllegalArgumentException("Unsorted global state IDs");
            this.bits = bits; this.palette = palette.clone(); this.storage = storage.clone();
            this.globalIds = globalIds == null ? null : globalIds.clone();
        }
        public String state(int x, int y, int z) {
            return palette[index(x,y,z)];
        }
        public String[] palette() { return palette.clone(); }
        public boolean uniform(){return bits==0;}
        public int index(int x,int y,int z) {
            return paletteIndex(raw(x,y,z));
        }
        /** The packed value stored for a cell, before any global-ID lookup. */
        public int raw(int x,int y,int z) {
            return packedId(bits, storage, x + z * 16 + y * 256);
        }
        public int paletteIndex(int raw) {
            int id = globalIds != null ? Arrays.binarySearch(globalIds, raw) : raw;
            if (id < 0 || id >= palette.length) throw new IllegalArgumentException("Missing copied block palette entry");
            return id;
        }
        public long estimatedBytes() {
            long bytes = 96L + palette.length * 8L + storage.length * 8L + (globalIds == null ? 0 : globalIds.length * 4L);
            for (String name : palette) bytes += 64L + name.length() * 2L;
            return bytes;
        }
        public boolean same(BlockSection other){return bits==other.bits&&Arrays.equals(palette,other.palette)
                &&Arrays.equals(storage,other.storage)&&Arrays.equals(globalIds,other.globalIds);}
        public void write(java.io.DataOutput out)throws java.io.IOException{
            out.writeByte(bits);out.writeInt(palette.length);for(var name:palette)out.writeUTF(name);
            out.writeInt(storage.length);for(long value:storage)out.writeLong(value);
            out.writeBoolean(globalIds!=null);if(globalIds!=null)for(int id:globalIds)out.writeInt(id);
        }
        public static BlockSection read(java.io.DataInput in)throws java.io.IOException{
            int bits=in.readUnsignedByte(),count=in.readInt();if(bits>31||count<1||count>4096)throw new java.io.IOException("Invalid native palette");
            var palette=new String[count];for(int i=0;i<count;i++)palette[i]=in.readUTF();
            int size=in.readInt(),expected=bits==0?0:(4096+64/bits-1)/(64/bits);if(size!=expected)throw new java.io.IOException("Invalid native words");
            var words=new long[size];for(int i=0;i<size;i++)words[i]=in.readLong();
            int[] global=null;if(in.readBoolean()){global=new int[count];for(int i=0;i<count;i++)global[i]=in.readInt();}
            try{
                var result=new BlockSection(bits,palette,words,global);
                if(bits!=0)for(int i=0;i<4096;i++)result.index(i&15,i>>>8,(i>>>4)&15);
                return result;
            }catch(IllegalArgumentException error){throw new java.io.IOException("Invalid native blocks",error);}
        }
        public static int packedId(int bits, long[] storage, int index) {
            if (bits == 0) return 0;
            int perLong = 64 / bits;
            return (int) (storage[index / perLong] >>> ((index % perLong) * bits) & ((1L << bits) - 1));
        }
    }

    /** A copied 3-D nibble layer, repeated X/Z plane, or a constant, never a live DataLayer. */
    public static final class LightSection {
        private static final LightSection[] CONSTANTS=new LightSection[16];
        static{for(int i=0;i<CONSTANTS.length;i++)CONSTANTS[i]=new LightSection(null,i,false);}
        private final byte[] values;
        private final int constant;
        private final boolean column;
        private LightSection(byte[] values, int constant, boolean column) {
            if (values == null ? constant < 0 || constant > 15 : values.length != (column ? 128 : 2048))
                throw new IllegalArgumentException("Invalid light snapshot");
            this.values = values == null ? null : values.clone(); this.constant = constant; this.column = column;
        }
        public static LightSection constant(int value) {if(value<0||value>15)throw new IllegalArgumentException("Invalid light");return CONSTANTS[value];}
        public static LightSection layer(byte[] values) { return new LightSection(values, 0, false); }
        public static LightSection column(byte[] values) { return new LightSection(values, 0, true); }
        public int value(int x, int y, int z) {
            if (values == null) return constant;
            int index = x + z * 16 + (column ? 0 : y * 256);
            return values[index >> 1] >> ((index & 1) * 4) & 15;
        }
        public long estimatedBytes() { return values == null ? 32 : 48 + values.length; }
        public boolean same(LightSection other){return constant==other.constant&&column==other.column&&Arrays.equals(values,other.values);}
        public void write(java.io.DataOutput out)throws java.io.IOException{out.writeByte(constant);out.writeBoolean(column);out.writeInt(values==null?0:values.length);if(values!=null)out.write(values);}
        public static LightSection read(java.io.DataInput in)throws java.io.IOException{
            int constant=in.readUnsignedByte();boolean column=in.readBoolean();int count=in.readInt();
            if(constant>15||count!=0&&count!=(column?128:2048))throw new java.io.IOException("Invalid native light");
            byte[] values=count==0?null:new byte[count];if(values!=null)in.readFully(values);return new LightSection(values,constant,column);
        }
    }
}
