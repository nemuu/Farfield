package dev.farfield.lod.facts;

import dev.farfield.lod.facts.WorldSectionFacts;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Objects;

/** Owned immutable input for a background facts assembler. It retains no Minecraft objects. */
public class CapturedNeighborhood {
    public static final int NOISE_EXTENT = WorldSectionFacts.EXTENT / 4 + 2;
    /**
     * farfield.bulkPages (default on): pages are filled half-row by half-row (8 contiguous cells of one section) with
     * one packed-word lookup per half-row, instead of four virtual per-cell lookups that each divide to find a word.
     * Output, including palette first-use order, is identical; about 70% of each live build was this assembly.
     */
    private static final boolean BULK_PAGES=dev.farfield.client.ExecutionDefaults.enabled("farfield.bulkPages");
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
        return ()->source(zoom());
    }
    private boolean zoomReady;private BiomeZoomSampler zoom;
    /** The seeded zoom table for this neighbourhood, or null when every noise biome is the same. Built once. */
    private synchronized BiomeZoomSampler zoom(){
        if(!zoomReady){
            int originX=key.x()*16,originY=key.originBlockY(),originZ=key.z()*16;
            int quartMinX=(originX-WorldSectionFacts.HALO-2)>>2;
            int quartMinY=(originY-WorldSectionFacts.HALO-2)>>2;
            int quartMinZ=(originZ-WorldSectionFacts.HALO-2)>>2;
            boolean uniform=true;
            for(int i=1;i<noiseBiomes.length;i++)if(!Objects.equals(noiseBiomes[0],noiseBiomes[i])){uniform=false;break;}
            zoom=uniform?null:new BiomeZoomSampler(biomeSeed,quartMinX,quartMinY,quartMinZ,NOISE_EXTENT);
            zoomReady=true;
        }
        return zoom;
    }
    /** Every block key any page of this neighbourhood can hold: whole copied palettes plus air, duplicates allowed. */
    public java.util.List<String> blockKeySuperset(){
        var keys=new java.util.ArrayList<String>();keys.add("minecraft:air");
        for(var section:blocks)if(section!=null)java.util.Collections.addAll(keys,section.palette);
        return keys;
    }
    /** Every biome key any page of this neighbourhood can hold: the copied noise biomes, duplicates allowed. */
    public java.util.List<String> biomeKeySuperset(){
        var keys=new java.util.ArrayList<String>();String last=null;
        for(var biome:noiseBiomes)if(biome!=null&&biome!=last){keys.add(biome);last=biome;}
        return keys;
    }
    /** Bytes of a bake window for {@link #fillBakeWindow}: the cell window and a biome plane of {@code margin}. */
    public static long bakeWindowBytes(int margin){int side=16+2*margin;return 18L*18*18*8+side*side*16L*4;}
    /**
     * The bake's numeric window read straight from the copied sections (farfield.directBakeWindow). Every cell is the
     * sample a page-backed {@link WorldSectionFacts.MappedView} row copy returns for this neighbourhood, so no page, page
     * palette or binding is built.
     * <ul>
     * <li>{@code cells}: x and z in [-1,16], y in [-1,16] around the core; x fastest, then z, then y.</li>
     * <li>{@code biomes}: global biome IDs (-1 for none) for x and z in [-margin,16+margin) and core y in [0,16); x
     * fastest.</li>
     * </ul>
     */
    public void fillBakeWindow(NumericFactRegistry registry,long[] cells,int[] biomes,int margin){
        fillBakeBlocks(registry,cells);fillBakeBiomes(registry,cells,biomes,margin);
    }
    /**
     * The window's block IDs and light (as {@link #fillBakeWindow}); every biome field is left unknown (-1) for
     * {@link #fillBakeBiomes}. A bake whose cells never ask for a biome skips the zoom entirely.
     */
    public void fillBakeBlocks(NumericFactRegistry registry,long[] cells){
        int ox=key.x()*16,oy=key.originBlockY(),oz=key.z()*16;
        Objects.checkFromIndexSize(0,18*18*18,cells.length);
        var rows=new WindowRows(registry);int air=registry.blockId("minecraft:air");int[] biome=new int[18];Arrays.fill(biome,-1);
        for(int dy=-1;dy<=16;dy++){
            int y=oy+dy;boolean outside=y<minY||(long)y>=minY+(long)height;int outsideLight=(hasSky&&y>=minY?15:0)<<4;
            for(int dz=-1;dz<=16;dz++){
                int z=oz+dz,at=(dz+1)*18+(dy+1)*324;
                // A page writes air and zero block light outside the dimension; unknown neighbours are -1 with light 0.
                if(outside){for(int k=0;k<18;k++)cells[at+k]=NumericFactRegistry.sample(air,-1,outsideLight);continue;}
                int sections=((z-oz+16)>>4)*3+((y-oy+16)>>4)*9,local=(z&15)*16+(y&15)*256;
                cells[at]=rows.cell(sections,local+15,-1);
                rows.center(sections+1,local,biome,cells,at+1);
                cells[at+17]=rows.cell(sections+2,local,-1);
            }
        }
    }
    /** Fills the biome plane and writes each window cell's biome field, leaving its block and light as they are. */
    public void fillBakeBiomes(NumericFactRegistry registry,long[] cells,int[] biomes,int margin){
        if(margin<0||margin>WorldSectionFacts.HALO)throw new IllegalArgumentException("Invalid biome margin");
        int ox=key.x()*16,oy=key.originBlockY(),oz=key.z()*16,side=16+2*margin;
        Objects.checkFromIndexSize(0,18*18*18,cells.length);Objects.checkFromIndexSize(0,side*side*16,biomes.length);
        var lookup=new BiomeRows(registry);
        // The plane first: with a margin, the window's core rows are a slice of it.
        for(int dy=0;dy<16;dy++)for(int dz=-margin;dz<16+margin;dz++)
            lookup.row(ox-margin,oy+dy,oz+dz,side,biomes,(dz+margin)*side+dy*side*side);
        int[] biome=new int[18];
        for(int dy=-1;dy<=16;dy++)for(int dz=-1;dz<=16;dz++){
            int at=(dz+1)*18+(dy+1)*324;
            if(margin>=1&&dy>=0&&dy<16)System.arraycopy(biomes,(dz+margin)*side+dy*side*side+margin-1,biome,0,18);
            else lookup.row(ox-1,oy+dy,oz+dz,18,biome,0);
            for(int k=0;k<18;k++)cells[at+k]=(cells[at+k]&~BIOME_FIELD)|(long)(biome[k]<0?0xffffff:biome[k])<<32;
        }
    }
    private static final long BIOME_FIELD=0xffffffL<<32;
    /** Window cells of one call: global block IDs per section, and the core row through bulk reads like fillPage. */
    private final class WindowRows {
        private final NumericFactRegistry registry;
        private final int[][] ids=new int[27][];
        private final int[] lastRaw=new int[27],lastIndex=new int[27],raws=new int[8];
        private final byte[] blockOut=new byte[16],skyOut=new byte[16];
        WindowRows(NumericFactRegistry registry){this.registry=registry;Arrays.fill(lastRaw,-1);}
        private int block(int section,BlockSection source,int raw){
            int index;
            if(raw==lastRaw[section])index=lastIndex[section];
            else{index=source.paletteIndex(raw);lastRaw[section]=raw;lastIndex[section]=index;}
            int[] mapping=ids[section];if(mapping==null)ids[section]=mapping=source.boundIds(registry);
            return mapping[index];
        }
        long cell(int section,int local,int biome){
            var source=blocks[section];if(source==null)return NumericFactRegistry.sample(-1,biome,0);
            int block=block(section,source,BlockSection.packedId(source.bits,source.storage,local));
            int x=local&15,z=(local>>>4)&15,y=local>>>8;
            return NumericFactRegistry.sample(block,biome,lightAt(blockLight[section],x,y,z)|lightAt(skyLight[section],x,y,z)<<4);
        }
        /** The 16 core-column cells of a window row (x 0..15), from {@code local}: two packed half-rows and two light fills. */
        void center(int section,int local,int[] biome,long[] cells,int at){
            var source=blocks[section];
            if(source==null){for(int k=0;k<16;k++)cells[at+k]=NumericFactRegistry.sample(-1,biome[k+1],0);return;}
            LightSection.fill8(blockLight[section],local,blockOut,0);LightSection.fill8(blockLight[section],local+8,blockOut,8);
            LightSection.fill8(skyLight[section],local,skyOut,0);LightSection.fill8(skyLight[section],local+8,skyOut,8);
            for(int half=0;half<2;half++){
                source.raw8(local+half*8,raws);
                for(int k=0;k<8;k++){
                    int i=half*8+k;
                    cells[at+i]=NumericFactRegistry.sample(block(section,source,raws[k]),biome[i+1],Math.max(0,blockOut[i])|Math.max(0,skyOut[i])<<4);
                }
            }
        }
    }
    /** A page's light for a present section: an absent layer is unknown, which a bake sample reads as zero. */
    private static int lightAt(LightSection layer,int x,int y,int z){return layer==null?0:layer.value(x&15,y&15,z&15);}
    /** fillPage's biome rows, mapped to global IDs instead of page palette IDs. */
    private final class BiomeRows {
        private final BiomeZoomSampler zoom=zoom();
        private final NumericFactRegistry registry;
        private final int[] ids;
        private final byte[] uniformCorners;
        private final double[][] squares;
        BiomeRows(NumericFactRegistry registry){
            this.registry=registry;ids=new int[zoom==null?1:noiseBiomes.length];Arrays.fill(ids,-2);
            uniformCorners=zoom==null?null:new byte[zoom.cells()];squares=zoom==null?null:new double[zoom.cells()][];
        }
        private int id(int index){
            int value=ids[index];
            if(value==-2){String name=noiseBiomes[index];ids[index]=value=name==null?-1:registry.biomeId(name);}
            return value;
        }
        void row(int x,int y,int z,int count,int[] out,int at){
            if(zoom==null){Arrays.fill(out,at,at+count,id(0));return;}
            if(FastAppearance.ENABLED){
                // The quart cell each position lies in, without the vanilla zoom.
                for(int i=0;i<count;i++){int quart=zoom.quartIndex(x+i,y,z);out[at+i]=id(quart>=0?quart:zoom.index(x+i,y,z));}
                return;
            }
            for(int i=0;i<count;){
                int cx=x+i,run=Math.min(4-((cx-2)&3),count-i);
                int base=zoom.baseIndex(cx,y,z);
                if(base<0)for(int k=0;k<run;k++)out[at+i+k]=id(zoom.index(cx+k,y,z));
                else{
                    byte uniform=uniformCorners[base];
                    if(uniform==0)uniformCorners[base]=uniform=zoom.cornersEqual(base,noiseBiomes)?(byte)1:(byte)2;
                    if(uniform==1)Arrays.fill(out,at+i,at+i+run,id(base));
                    else{
                        var terms=squares[base];if(terms==null)squares[base]=terms=zoom.cornerSquares(base);
                        for(int k=0;k<run;k++)out[at+i+k]=id(zoom.index(base,terms,cx+k,y,z));
                    }
                }
                i+=run;
            }
        }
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
            private final int[] raws=new int[8];
            /** biomeId()'s palette step for a noise-biome index: first use assigns the next ID. */
            private int mappedBiome(int index,FactsAssembler.Palette palette){
                int mapped=biomeRemap[index];
                if(mapped==-2)biomeRemap[index]=mapped=palette.id(noiseBiomes[index]);
                return mapped;
            }
            @Override public boolean fillPage(int ox,int oy,int oz,int minY,int height,boolean sky,int[] out,int[] biomeOut,
                                              byte[] bl,byte[] sl,FactsAssembler.Palette bp,FactsAssembler.Palette mp){
                if(!BULK_PAGES)return false;
                // Page order is x fastest, then z, then y; each 16-cell row is two half-rows in two sections.
                for(int ly=0;ly<16;ly++){
                    int y=oy+ly;boolean outside=y<minY||(long)y>=minY+(long)height;byte outsideSky=(byte)(sky&&y>=minY?15:0);
                    for(int lz=0;lz<16;lz++){
                        int z=oz+lz;
                        for(int half=0;half<2;half++){
                            int x0=ox+half*8,at=half*8+lz*16+ly*256;
                            if(outside){
                                Arrays.fill(out,at,at+8,0);Arrays.fill(bl,at,at+8,(byte)0);Arrays.fill(sl,at,at+8,outsideSky);continue;
                            }
                            int section=section(x0,y,z);var source=blocks[section];
                            if(source==null){Arrays.fill(out,at,at+8,-1);Arrays.fill(bl,at,at+8,(byte)-1);Arrays.fill(sl,at,at+8,(byte)-1);continue;}
                            int base=(x0&15)+(z&15)*16+(y&15)*256;
                            int[] mapping=blockRemaps[section];
                            if(mapping==null){mapping=new int[source.palette.length];Arrays.fill(mapping,-1);blockRemaps[section]=mapping;}
                            source.raw8(base,raws);
                            for(int k=0;k<8;k++){
                                int raw=raws[k],id;
                                if(raw==lastRaw[section])id=lastIndex[section];
                                else{id=source.paletteIndex(raw);lastRaw[section]=raw;lastIndex[section]=id;}
                                int mapped=mapping[id];
                                if(mapped<0)mapping[id]=mapped=bp.id(source.palette[id]);
                                out[at+k]=mapped;
                            }
                            LightSection.fill8(blockLight[section],base,bl,at);LightSection.fill8(skyLight[section],base,sl,at);
                        }
                    }
                }
                if(zoom==null)Arrays.fill(biomeOut,biomeId(ox,oy,oz,mp)); // one noise biome: every cell maps to it
                else{
                    // As biomeId() per cell, but a mixed quart's corner terms are computed once for the page instead of
                    // eight distances per cell (the largest single cost of assembly in mixed-biome terrain).
                    // Cells run along x in page order; up to four consecutive cells share one quart (and so one base),
                    // and a quart whose eight corners agree gives every one of them the same biome.
                    var squares=new double[zoom.cells()][];
                    for(int i=0;i<4096;){
                        int x=ox+(i&15),y=oy+(i>>>8),z=oz+((i>>>4)&15);
                        int run=Math.min(4-((x-2)&3),16-(i&15));
                        int base=zoom.baseIndex(x,y,z);
                        if(base<0)for(int k=0;k<run;k++)biomeOut[i+k]=mappedBiome(zoom.index(x+k,y,z),mp);
                        else{
                            byte uniform=uniformCorners[base];
                            if(uniform==0)uniformCorners[base]=uniform=zoom.cornersEqual(base,noiseBiomes)?(byte)1:(byte)2;
                            if(uniform==1)Arrays.fill(biomeOut,i,i+run,mappedBiome(base,mp));
                            else{
                                var terms=squares[base];if(terms==null)squares[base]=terms=zoom.cornerSquares(base);
                                for(int k=0;k<run;k++)biomeOut[i+k]=mappedBiome(zoom.index(base,terms,x+k,y,z),mp);
                            }
                        }
                        i+=run;
                    }
                }
                return true;
            }
        };
    }

    /** Native padded-long packing; global IDs are resolved through a copied sparse string table. */
    public static final class BlockSection {
        private final int bits;
        private final String[] palette;
        private final long[] storage;
        private final int[] globalIds;
        private long cachedBytes = -1L;
        /** Global block IDs of the palette for one registry; kept only when every entry is bound. */
        private record Bound(java.lang.ref.WeakReference<NumericFactRegistry> registry,int[] ids){}
        private volatile Bound bound;
        int[] boundIds(NumericFactRegistry registry){
            var value=bound;if(value!=null&&value.registry.get()==registry)return value.ids;
            int[] ids=new int[palette.length];boolean complete=true;
            for(int i=0;i<ids.length;i++){ids[i]=registry.blockId(palette[i]);complete&=ids[i]>=0;}
            // An unbound key may be bound later in the same registry; such palettes are mapped again on each use.
            if(complete)bound=new Bound(new java.lang.ref.WeakReference<>(registry),ids);
            return ids;
        }
        private BlockSection(int bits, String[] palette, long[] storage, int[] globalIds, boolean trusted) {
            this.bits = bits; this.palette = palette; this.storage = storage; this.globalIds = globalIds;
        }
        /** Wraps already-validated immutable arrays without cloning (for remote/decoded columns). */
        public static BlockSection trusted(int bits, String[] palette, long[] storage) {
            return new BlockSection(bits, palette, storage, null, true);
        }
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
        private record BoundIds(java.lang.ref.WeakReference<dev.farfield.lod.ids.IdPalette> palette, int[] states) {}
        private volatile BoundIds boundIds;
        int[] idStates(dev.farfield.lod.ids.IdPalette ids) {
            var value = boundIds;
            if (value != null && value.palette.get() == ids) return value.states;
            int[] states = new int[palette.length];
            for (int i = 0; i < states.length; i++) states[i] = ids.state(palette[i]);
            boundIds = new BoundIds(new java.lang.ref.WeakReference<>(ids), states);
            return states;
        }
        int[] fillIdCells(dev.farfield.lod.ids.IdPalette ids, LightSection blockLight, LightSection skyLight, int[] out) {
            return fillIdCellsInternal(ids, blockLight, skyLight, out, null);
        }
        private int[] fillIdCellsInternal(dev.farfield.lod.ids.IdPalette ids, LightSection blockLight, LightSection skyLight, int[] out, long[] hashOut) {
            int[] stateIds = idStates(ids);
            int constLight = (blockLight.values == null ? blockLight.constant : 0)
                    | ((skyLight.values == null ? skyLight.constant : 0) << 4);
            boolean fuseHashOnFill = hashOut != null && blockLight.values == null && skyLight.values == null;
            if (bits == 0) {
                int v = (stateIds[0] << 8) | constLight;
                Arrays.fill(out, v);
                if (fuseHashOnFill) hashOut[0] = 0L; // caller computes O(1) uniformHash
            } else {
                int[] shifted = new int[stateIds.length];
                for (int i = 0; i < stateIds.length; i++) shifted[i] = (stateIds[i] << 8) | constLight;
                int per = 64 / bits;
                long mask = (1L << bits) - 1;
                int cell = 0;
                if (globalIds == null) {
                    int sLen = shifted.length;
                    if (fuseHashOnFill && bits == 4) {
                        long h0 = dev.farfield.lod.ids.IdWorld.HASH_K0, h1 = dev.farfield.lod.ids.IdWorld.HASH_K1,
                                h2 = dev.farfield.lod.ids.IdWorld.HASH_K2, h3 = dev.farfield.lod.ids.IdWorld.HASH_K3;
                        for (int w = 0; w < 256; w++) {
                            long v = storage[w];
                            for (int q = 0; q < 4; q++) {
                                int r0 = (int) (v & 15), r1 = (int) ((v >>> 4) & 15), r2 = (int) ((v >>> 8) & 15), r3 = (int) ((v >>> 12) & 15);
                                if (r0 >= sLen || r1 >= sLen || r2 >= sLen || r3 >= sLen) throw new IllegalArgumentException("Missing copied block palette entry");
                                int c0 = shifted[r0], c1 = shifted[r1], c2 = shifted[r2], c3 = shifted[r3];
                                out[cell] = c0; out[cell + 1] = c1; out[cell + 2] = c2; out[cell + 3] = c3;
                                cell += 4;
                                h0 = (h0 ^ c0) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                                h1 = (h1 ^ c1) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                                h2 = (h2 ^ c2) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                                h3 = (h3 ^ c3) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                                v >>>= 16;
                            }
                        }
                        hashOut[0] = dev.farfield.lod.ids.IdWorld.finalizeEntryHash(h0, h1, h2, h3);
                        return out;
                    }
                    for (int w = 0; w < storage.length; w++) {
                        long v = storage[w];
                        int end = Math.min(4096, cell + per);
                        while (cell < end) {
                            int raw = (int) (v & mask);
                            if (raw >= sLen) throw new IllegalArgumentException("Missing copied block palette entry");
                            out[cell++] = shifted[raw];
                            v >>>= bits;
                        }
                    }
                } else {
                    int lastRaw = -1, lastCell = 0;
                    for (int w = 0; w < storage.length; w++) {
                        long v = storage[w];
                        int end = Math.min(4096, cell + per);
                        while (cell < end) {
                            int raw = (int) (v & mask);
                            if (raw != lastRaw) {
                                lastCell = shifted[paletteIndex(raw)];
                                lastRaw = raw;
                            }
                            out[cell++] = lastCell;
                            v >>>= bits;
                        }
                    }
                }
            }
            if (blockLight.values != null && skyLight.values != null && !blockLight.column && !skyLight.column) {
                byte[] bv = blockLight.values, sv = skyLight.values;
                if (hashOut != null) {
                    long h0 = dev.farfield.lod.ids.IdWorld.HASH_K0, h1 = dev.farfield.lod.ids.IdWorld.HASH_K1,
                            h2 = dev.farfield.lod.ids.IdWorld.HASH_K2, h3 = dev.farfield.lod.ids.IdWorld.HASH_K3;
                    for (int j = 0; j < 2048; j += 2) {
                        int bb0 = bv[j] & 255, sb0 = sv[j] & 255;
                        int bb1 = bv[j + 1] & 255, sb1 = sv[j + 1] & 255;
                        int idx = j << 1;
                        int c0 = out[idx] | (bb0 & 15) | ((sb0 & 15) << 4);
                        int c1 = out[idx + 1] | (bb0 >>> 4) | (sb0 & 0xF0);
                        int c2 = out[idx + 2] | (bb1 & 15) | ((sb1 & 15) << 4);
                        int c3 = out[idx + 3] | (bb1 >>> 4) | (sb1 & 0xF0);
                        out[idx] = c0; out[idx + 1] = c1; out[idx + 2] = c2; out[idx + 3] = c3;
                        h0 = (h0 ^ c0) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                        h1 = (h1 ^ c1) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                        h2 = (h2 ^ c2) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                        h3 = (h3 ^ c3) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                    }
                    hashOut[0] = dev.farfield.lod.ids.IdWorld.finalizeEntryHash(h0, h1, h2, h3);
                } else {
                    for (int j = 0; j < 2048; j++) {
                        int bb = bv[j] & 255, sb = sv[j] & 255;
                        int idx = j << 1;
                        out[idx] |= (bb & 15) | ((sb & 15) << 4);
                        out[idx + 1] |= (bb >>> 4) | (sb & 0xF0);
                    }
                }
            } else if (hashOut != null && blockLight.values == null && skyLight.values != null && !skyLight.column) {
                byte[] sv = skyLight.values;
                long h0 = dev.farfield.lod.ids.IdWorld.HASH_K0, h1 = dev.farfield.lod.ids.IdWorld.HASH_K1,
                        h2 = dev.farfield.lod.ids.IdWorld.HASH_K2, h3 = dev.farfield.lod.ids.IdWorld.HASH_K3;
                for (int j = 0; j < 2048; j += 2) {
                    int sb0 = sv[j] & 255, sb1 = sv[j + 1] & 255;
                    int idx = j << 1;
                    int c0 = out[idx] | ((sb0 & 15) << 4);
                    int c1 = out[idx + 1] | (sb0 & 0xF0);
                    int c2 = out[idx + 2] | ((sb1 & 15) << 4);
                    int c3 = out[idx + 3] | (sb1 & 0xF0);
                    out[idx] = c0; out[idx + 1] = c1; out[idx + 2] = c2; out[idx + 3] = c3;
                    h0 = (h0 ^ c0) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                    h1 = (h1 ^ c1) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                    h2 = (h2 ^ c2) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                    h3 = (h3 ^ c3) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                }
                hashOut[0] = dev.farfield.lod.ids.IdWorld.finalizeEntryHash(h0, h1, h2, h3);
            } else if (hashOut != null && blockLight.values != null && !blockLight.column && skyLight.values == null) {
                byte[] bv = blockLight.values;
                long h0 = dev.farfield.lod.ids.IdWorld.HASH_K0, h1 = dev.farfield.lod.ids.IdWorld.HASH_K1,
                        h2 = dev.farfield.lod.ids.IdWorld.HASH_K2, h3 = dev.farfield.lod.ids.IdWorld.HASH_K3;
                for (int j = 0; j < 2048; j += 2) {
                    int bb0 = bv[j] & 255, bb1 = bv[j + 1] & 255;
                    int idx = j << 1;
                    int c0 = out[idx] | (bb0 & 15);
                    int c1 = out[idx + 1] | (bb0 >>> 4);
                    int c2 = out[idx + 2] | (bb1 & 15);
                    int c3 = out[idx + 3] | (bb1 >>> 4);
                    out[idx] = c0; out[idx + 1] = c1; out[idx + 2] = c2; out[idx + 3] = c3;
                    h0 = (h0 ^ c0) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                    h1 = (h1 ^ c1) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                    h2 = (h2 ^ c2) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                    h3 = (h3 ^ c3) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                }
                hashOut[0] = dev.farfield.lod.ids.IdWorld.finalizeEntryHash(h0, h1, h2, h3);
            } else {
                if (blockLight.values != null) blockLight.applyNibbles(0, out);
                if (skyLight.values != null) skyLight.applyNibbles(4, out);
            }
            return out;
        }
        CoreSectionSource.PreparedNode toPreparedNode(dev.farfield.lod.ids.IdPalette ids, LightSection blockLight, LightSection skyLight) {
            return toPreparedNode(ids, blockLight, skyLight, null);
        }
        private static int[] fusedShiftScratch() {
            int[] s = FUSED_SHIFT_SCRATCH.get();
            return s;
        }
        private static final ThreadLocal<int[]> FUSED_SHIFT_SCRATCH = ThreadLocal.withInitial(() -> new int[64]);

        CoreSectionSource.PreparedNode toPreparedNode(dev.farfield.lod.ids.IdPalette ids, LightSection blockLight, LightSection skyLight, int[] scratchCells) {
            int[] stateIds = idStates(ids);
            int stateMask = 0;
            for (int s : stateIds) stateMask |= ids.flags(s);
            int bConst = blockLight.uniformNibbleValue(), sConst = skyLight.uniformNibbleValue();
            byte[] bLayer = bConst >= 0 ? null : blockLight.toLayerBytes(), sLayer = sConst >= 0 ? null : skyLight.toLayerBytes();
            boolean lightSame = bLayer == null && sLayer == null;
            int firstLight = lightSame ? ((bConst & 15) | ((sConst & 15) << 4)) : 0;
            if (bits == 0 || stateIds.length == 1) {
                var node = dev.farfield.lod.ids.IdNode.ofUniformState(stateIds[0], bLayer, (byte) Math.max(0, bConst), sLayer, (byte) Math.max(0, sConst));
                int[] cells = lightSame ? null : (scratchCells != null ? node.cellsInto(scratchCells) : node.cells());
                return new CoreSectionSource.PreparedNode(node, cells, stateMask, lightSame, firstLight, 0L);
            }
            boolean needCells = !lightSame || (stateMask & (dev.farfield.lod.ids.IdPalette.SOLID | dev.farfield.lod.ids.IdPalette.FLUID)) != 0;
            long[] hashOut = scratchCells != null ? new long[1] : null;
            if (globalIds == null && bits >= 1 && bits <= 12 && storage.length == (4096 + 64 / bits - 1) / (64 / bits)) {
                var bByte = (byte) Math.max(0, bConst);
                var sByte = (byte) Math.max(0, sConst);
                int targetBits = 32 - Integer.numberOfLeadingZeros(stateIds.length - 1);
                if (needCells && bits == 4 && storage.length == 256 && targetBits >= 1 && targetBits <= 4
                        && !blockLight.column && !skyLight.column) {
                    int[] out = scratchCells != null ? scratchCells : new int[4096];
                    int[] shifted = fusedShiftScratch();
                    if (shifted.length < stateIds.length) {
                        shifted = new int[stateIds.length];
                        FUSED_SHIFT_SCRATCH.set(shifted);
                    }
                    int constLight = (bLayer == null ? Math.max(0, bConst) : 0) | ((sLayer == null ? Math.max(0, sConst) : 0) << 4);
                    for (int i = 0; i < stateIds.length; i++) shifted[i] = (stateIds[i] << 8) | constLight;
                    long[] packed = targetBits == 4 ? storage.clone() : new long[(4096 * targetBits + 63) / 64];
                    long contentHash = fusedUnpackRepackHash4(storage, shifted, stateIds.length, bLayer, sLayer, targetBits, packed, out);
                    var node = dev.farfield.lod.ids.IdNode.ofDirect(stateIds.clone(), targetBits, packed, bLayer, bByte, sLayer, sByte);
                    return new CoreSectionSource.PreparedNode(node, out, stateMask, lightSame, firstLight, scratchCells != null ? contentHash : 0L);
                }
                var node = ((bits == 1 || bits == 2 || bits == 4 || bits == 8) && targetBits == bits)
                        ? dev.farfield.lod.ids.IdNode.ofDirect(stateIds.clone(), bits, storage.clone(), bLayer, bByte, sLayer, sByte)
                        : dev.farfield.lod.ids.IdNode.repackLocal(stateIds.clone(), bits, storage, bLayer, bByte, sLayer, sByte);
                int[] cells = needCells ? fillIdCellsInternal(ids, blockLight, skyLight, scratchCells != null ? scratchCells : new int[4096], hashOut) : null;
                return new CoreSectionSource.PreparedNode(node, cells, stateMask, lightSame, firstLight, hashOut != null ? hashOut[0] : 0L);
            }
            int[] cells = fillIdCellsInternal(ids, blockLight, skyLight, scratchCells != null ? scratchCells : new int[4096], hashOut);
            var node = dev.farfield.lod.ids.IdNode.of(cells);
            return new CoreSectionSource.PreparedNode(node, node.uniformValue() || !needCells ? null : cells, stateMask, lightSame, firstLight, hashOut != null ? hashOut[0] : 0L);
        }

        private static long fusedUnpackRepackHash4(
                long[] storage, int[] shifted, int sLen, byte[] bv, byte[] sv, int targetBits, long[] packed, int[] out) {
            long h0 = dev.farfield.lod.ids.IdWorld.HASH_K0, h1 = dev.farfield.lod.ids.IdWorld.HASH_K1,
                    h2 = dev.farfield.lod.ids.IdWorld.HASH_K2, h3 = dev.farfield.lod.ids.IdWorld.HASH_K3;
            long outAcc = 0L;
            int outShift = 0, outWordIdx = 0;
            int cell = 0;
            for (int w = 0; w < 256; w++) {
                long v = storage[w];
                int j = w << 3;
                for (int q = 0; q < 4; q++, cell += 4, j += 2) {
                    int r0 = (int) (v & 15), r1 = (int) ((v >>> 4) & 15), r2 = (int) ((v >>> 8) & 15), r3 = (int) ((v >>> 12) & 15);
                    if (r0 >= sLen || r1 >= sLen || r2 >= sLen || r3 >= sLen) {
                        throw new IllegalArgumentException("Missing copied block palette entry");
                    }
                    int c0 = shifted[r0], c1 = shifted[r1], c2 = shifted[r2], c3 = shifted[r3];
                    if (bv != null && sv != null) {
                        int bb0 = bv[j] & 255, sb0 = sv[j] & 255;
                        int bb1 = bv[j + 1] & 255, sb1 = sv[j + 1] & 255;
                        c0 |= (bb0 & 15) | ((sb0 & 15) << 4);
                        c1 |= (bb0 >>> 4) | (sb0 & 0xF0);
                        c2 |= (bb1 & 15) | ((sb1 & 15) << 4);
                        c3 |= (bb1 >>> 4) | (sb1 & 0xF0);
                    } else if (bv != null) {
                        int bb0 = bv[j] & 255, bb1 = bv[j + 1] & 255;
                        c0 |= bb0 & 15;
                        c1 |= bb0 >>> 4;
                        c2 |= bb1 & 15;
                        c3 |= bb1 >>> 4;
                    } else if (sv != null) {
                        int sb0 = sv[j] & 255, sb1 = sv[j + 1] & 255;
                        c0 |= (sb0 & 15) << 4;
                        c1 |= sb0 & 0xF0;
                        c2 |= (sb1 & 15) << 4;
                        c3 |= sb1 & 0xF0;
                    }
                    out[cell] = c0; out[cell + 1] = c1; out[cell + 2] = c2; out[cell + 3] = c3;
                    h0 = (h0 ^ c0) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                    h1 = (h1 ^ c1) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                    h2 = (h2 ^ c2) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                    h3 = (h3 ^ c3) * dev.farfield.lod.ids.IdWorld.HASH_K1;
                    if (targetBits == 1) {
                        int pack4 = r0 | (r1 << 1) | (r2 << 2) | (r3 << 3);
                        outAcc |= ((long) pack4) << outShift;
                        outShift += 4;
                        if (outShift == 64) { packed[outWordIdx++] = outAcc; outAcc = 0L; outShift = 0; }
                    } else if (targetBits == 2) {
                        int pack8 = r0 | (r1 << 2) | (r2 << 4) | (r3 << 6);
                        outAcc |= ((long) pack8) << outShift;
                        outShift += 8;
                        if (outShift == 64) { packed[outWordIdx++] = outAcc; outAcc = 0L; outShift = 0; }
                    } else if (targetBits == 3) {
                        long pack12 = r0 | (r1 << 3) | (r2 << 6) | (r3 << 9);
                        outAcc |= pack12 << outShift;
                        outShift += 12;
                        if (outShift >= 64) {
                            packed[outWordIdx++] = outAcc;
                            outShift -= 64;
                            outAcc = outShift == 0 ? 0L : (pack12 >>> (12 - outShift));
                        }
                    }
                    v >>>= 16;
                }
            }
            if (targetBits == 3 && outShift > 0) packed[outWordIdx] = outAcc;
            return dev.farfield.lod.ids.IdWorld.finalizeEntryHash(h0, h1, h2, h3);
        }
        /** raw() of the 8 cells from {@code base} (same y and z, ascending x), one packed-word lookup in all. */
        void raw8(int base,int[] out){
            if(bits==0){Arrays.fill(out,0,8,0);return;}
            int per=64/bits,word=base/per,offset=base-word*per;long mask=(1L<<bits)-1,value=storage[word]>>>(offset*bits);
            for(int k=0;;){
                out[k]=(int)(value&mask);
                if(++k==8)return;
                if(++offset==per){offset=0;value=storage[++word];}else value>>>=bits;
            }
        }
        public int paletteIndex(int raw) {
            int id = globalIds != null ? Arrays.binarySearch(globalIds, raw) : raw;
            if (id < 0 || id >= palette.length) throw new IllegalArgumentException("Missing copied block palette entry");
            return id;
        }
        public long estimatedBytes() {
            long cached = cachedBytes;
            if (cached >= 0L) return cached;
            long bytes = 96L + palette.length * 8L + storage.length * 8L + (globalIds == null ? 0 : globalIds.length * 4L);
            for (String name : palette) bytes += 64L + name.length() * 2L;
            cachedBytes = bytes;
            return bytes;
        }
        boolean allPaletteAir() {
            for (String s : palette) {
                if (!"minecraft:air".equals(s) && !"minecraft:cave_air".equals(s) && !"minecraft:void_air".equals(s)) return false;
            }
            return true;
        }
        public boolean same(BlockSection other){return bits==other.bits&&Arrays.equals(palette,other.palette)
                &&Arrays.equals(storage,other.storage)&&Arrays.equals(globalIds,other.globalIds);}
        long fastHash(){
            long h=0x9E3779B97F4A7C15L^bits;
            for(String s:palette){h=h*0xBF58476D1CE4E5B9L^(s.hashCode()&0xffffffffL);h^=h>>>31;}
            for(long v:storage){h^=v;h*=0x94D049BB133111EBL;h^=h>>>31;}
            if(globalIds!=null)for(int g:globalIds){h^=g;h*=0xBF58476D1CE4E5B9L;h^=h>>>31;}
            return h;
        }
        public void write(java.io.DataOutput out)throws java.io.IOException{
            out.writeByte(bits);out.writeInt(palette.length);for(var name:palette)out.writeUTF(name);
            out.writeInt(storage.length);for(long value:storage)out.writeLong(value);
            out.writeBoolean(globalIds!=null);if(globalIds!=null)for(int id:globalIds)out.writeInt(id);
        }
        public static BlockSection read(java.io.DataInput in)throws java.io.IOException{
            int bits=in.readUnsignedByte(),count=in.readInt();if(bits>31||count<1||count>4096)throw new java.io.IOException("Invalid native palette");
            var palette=new String[count];for(int i=0;i<count;i++)palette[i]=in.readUTF();
            int size=in.readInt(),expected=bits==0?0:(4096+64/bits-1)/(64/bits);if(size!=expected)throw new java.io.IOException("Invalid native words");
            // One bulk read (big-endian, as writeLong wrote them) instead of eight single-byte stream reads per word.
            var words=new long[size];
            if(size>0){var bytes=new byte[size*8];in.readFully(bytes);java.nio.ByteBuffer.wrap(bytes).asLongBuffer().get(words);}
            int[] global=null;if(in.readBoolean()){global=new int[count];for(int i=0;i<count;i++)global[i]=in.readInt();}
            try{
                var result=new BlockSection(bits,palette,words,global);
                if(bits!=0)result.validateCells();
                return result;
            }catch(IllegalArgumentException error){throw new java.io.IOException("Invalid native blocks",error);}
        }
        /** Every one of the 4096 cells must name a palette entry, exactly as {@link #index} requires, in one pass. */
        void validateCells(){
            int perLong=64/bits;long mask=(1L<<bits)-1;
            if(globalIds==null&&bits<13&&palette.length>=(1<<bits))return; // every packed value addresses an entry
            int last=-1;
            for(int i=0,w=0;i<4096;w++){
                long word=storage[w];
                for(int j=0;j<perLong&&i<4096;j++,i++){
                    int raw=(int)(word>>>(j*bits)&mask);
                    if(globalIds==null){if(raw>=palette.length)throw new IllegalArgumentException("Missing copied block palette entry");}
                    else if(raw!=last){if(Arrays.binarySearch(globalIds,raw)<0)throw new IllegalArgumentException("Missing copied block palette entry");last=raw;}
                }
            }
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
        private LightSection(byte[] values, int constant, boolean column, boolean trusted) {
            this.values = values; this.constant = constant; this.column = column;
        }
        public static LightSection constant(int value) {if(value<0||value>15)throw new IllegalArgumentException("Invalid light");return CONSTANTS[value];}
        public static LightSection layer(byte[] values) { return new LightSection(values, 0, false); }
        /** Wraps an already-immutable 2048-byte nibble layer without cloning. */
        public static LightSection trustedLayer(byte[] values) {
            if (values == null || values.length != 2048) throw new IllegalArgumentException("Invalid light snapshot");
            return new LightSection(values, 0, false, true);
        }
        public static LightSection column(byte[] values) { return new LightSection(values, 0, true); }
        public int value(int x, int y, int z) {
            if (values == null) return constant;
            int index = x + z * 16 + (column ? 0 : y * 256);
            return values[index >> 1] >> ((index & 1) * 4) & 15;
        }
        public long estimatedBytes() { return values == null ? 32 : 48 + values.length; }
        /** value() of the 8 cells from section index {@code base} (ascending x) into out[at..at+8); -1 for no layer. */
        static void fill8(LightSection layer,int base,byte[] out,int at){
            if(layer==null){Arrays.fill(out,at,at+8,(byte)-1);return;}
            if(layer.values==null){Arrays.fill(out,at,at+8,(byte)layer.constant);return;}
            int first=layer.column?base&255:base;
            for(int k=0;k<8;k++){int index=first+k;out[at+k]=(byte)(layer.values[index>>1]>>((index&1)*4)&15);}
        }
        boolean isConstant(){return values==null;}
        int constantValue(){return constant;}
        int uniformNibbleValue(){
            if(values==null)return constant;
            int b0=values[0]&255;int low=b0&15;
            if(low!=(b0>>>4))return -1;
            byte expected=(byte)b0;
            for(int i=1;i<values.length;i++)if(values[i]!=expected)return -1;
            return low;
        }
        byte[] toLayerBytes(){
            if(values==null)return null;
            if(!column)return values;
            byte[] full=new byte[2048];
            for(int y=0;y<16;y++)System.arraycopy(values,0,full,y*128,128);
            return full;
        }
        void applyNibbles(int shift,int[] out){
            if(values==null)return;
            if(column){
                for(int y=0,base=0;y<16;y++,base+=256)
                    for(int j=0;j<128;j++){
                        int b=values[j]&255;
                        out[base+(j<<1)]|=(b&15)<<shift;
                        out[base+(j<<1)+1]|=(b>>>4)<<shift;
                    }
            }else{
                for(int j=0;j<2048;j++){
                    int b=values[j]&255;
                    out[j<<1]|=(b&15)<<shift;
                    out[(j<<1)+1]|=(b>>>4)<<shift;
                }
            }
        }
        public boolean same(LightSection other){return constant==other.constant&&column==other.column&&Arrays.equals(values,other.values);}
        long fastHash(){
            long h=(constant*0x9E3779B97F4A7C15L)^(column?0xD6E8FEB86659FD93L:0L);
            if(values!=null){
                int i=0;
                for(;i+8<=values.length;i+=8){
                    long v=(values[i]&0xffL)|((values[i+1]&0xffL)<<8)|((values[i+2]&0xffL)<<16)|((values[i+3]&0xffL)<<24)
                            |((values[i+4]&0xffL)<<32)|((values[i+5]&0xffL)<<40)|((values[i+6]&0xffL)<<48)|((values[i+7]&0xffL)<<56);
                    h^=v;h*=0xBF58476D1CE4E5B9L;h^=h>>>31;
                }
                for(;i<values.length;i++){h^=values[i]&0xffL;h*=0xBF58476D1CE4E5B9L;h^=h>>>31;}
            }
            return h;
        }
        public void write(java.io.DataOutput out)throws java.io.IOException{out.writeByte(constant);out.writeBoolean(column);out.writeInt(values==null?0:values.length);if(values!=null)out.write(values);}
        public static LightSection read(java.io.DataInput in)throws java.io.IOException{
            int constant=in.readUnsignedByte();boolean column=in.readBoolean();int count=in.readInt();
            if(constant>15||count!=0&&count!=(column?128:2048))throw new java.io.IOException("Invalid native light");
            byte[] values=count==0?null:new byte[count];if(values!=null)in.readFully(values);return new LightSection(values,constant,column);
        }
    }
}
