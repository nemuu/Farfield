package dev.farfield.server.protocol;

import java.util.*;

/** Immutable resource-independent native sections. No block entities, inventory, structures, or world seed. */
public final class NativeColumn {
    public final int x, z, minY, height;
    public final boolean sky;
    private final Map<Integer, Section> sections;
    private final Section[] vertical;
    /** Per vertical slot: the nearest slot above with sky light data, or -1 (open sky). Replaces a per-sample scan. */
    private final int[] skyAbove;

    public NativeColumn(int x, int z, int minY, int height, boolean sky, Map<Integer, Section> sections) {
        if (Math.abs((long) x) > 1_875_000 || Math.abs((long) z) > 1_875_000
                || minY % 16 != 0 || minY < -2048 || height < 16 || height > 4096 || height % 16 != 0
                || (long) minY + height > 4096 || sections.size() > height / 16 + 2)
            throw new IllegalArgumentException("Invalid column geometry");
        for (int y : sections.keySet()) if (y < minY / 16 - 1 || y > (minY + height) / 16)
            throw new IllegalArgumentException("Section outside column");
        this.x=x;this.z=z;this.minY=minY;this.height=height;this.sky=sky;this.sections=Map.copyOf(sections);
        vertical=new Section[height/16+2];for(var entry:sections.entrySet())vertical[entry.getKey()-minY/16+1]=entry.getValue();
        skyAbove=new int[vertical.length];
        for(int slot=vertical.length-1,nearest=-1;slot>=0;slot--){skyAbove[slot]=nearest;if(vertical[slot]!=null&&vertical[slot].sun!=null)nearest=slot;}
    }
    public Map<Integer,Section> sections(){return sections;}
    public long estimatedBytes(){long total=256L+vertical.length*8L+skyAbove.length*4L;for(Section s:sections.values())total+=s.bytes();return total;}
    /** A scheduling hint only; every section, including air, is still committed. */
    public int highestOccupiedSection(){
        int result=minY/16;
        for(var entry:sections.entrySet())if(entry.getKey()>=minY/16&&entry.getKey()<(minY+height)/16)
            for(String state:entry.getValue().states)
                if(!state.equals("minecraft:air")&&!state.equals("minecraft:cave_air")&&!state.equals("minecraft:void_air")){
                    result=Math.max(result,entry.getKey());break;
                }
        return result;
    }
    /** Changed terrain/biome sections, excluding light-only churn. */
    public Set<Integer> changedSections(NativeColumn other){
        if(x!=other.x||z!=other.z||minY!=other.minY||height!=other.height||sky!=other.sky)
            throw new IllegalArgumentException("Different column geometry");
        var result=new TreeSet<Integer>();result.addAll(sections.keySet());result.addAll(other.sections.keySet());
        result.removeIf(y->sameTerrain(sections.get(y),other.sections.get(y)));return Set.copyOf(result);
    }
    private static boolean sameTerrain(Section a,Section b){
        return a==b||a!=null&&b!=null&&Arrays.equals(a.states,b.states)&&Arrays.equals(a.blocks,b.blocks)
                &&Arrays.equals(a.biomes,b.biomes)&&Arrays.equals(a.noise,b.noise);
    }
    /** Schedule actual terrain edits ahead of ordinary lighting churn during initial coverage. */
    public boolean sameTerrain(NativeColumn other){
        if(x!=other.x||z!=other.z||minY!=other.minY||height!=other.height||sky!=other.sky||!sections.keySet().equals(other.sections.keySet()))return false;
        for(var entry:sections.entrySet())if(!sameTerrain(entry.getValue(),other.sections.get(entry.getKey())))return false;
        return true;
    }
    public long bytes(){return 152+vertical.length*8L+sections.values().stream().mapToLong(Section::bytes).sum();}
    private Section section(int y){return vertical[y-(minY>>4)+1];}
    /** The stored section at this section Y, or null when the save holds none (all air, light from above). */
    public Section sectionAt(int sectionY){
        int slot=sectionY-(minY>>4)+1;return slot<0||slot>=vertical.length?null:vertical[slot];
    }
    /** True when the section contains no non-air block states. */
    public boolean isAirSection(int sectionY){
        var s=sectionAt(sectionY);if(s==null||s.states.length==0)return true;
        for(String state:s.states)if(!CoarseColumn.air(state))return false;
        return true;
    }
    /** True when the section is pure air with no stored block/sky light array and open sky above. */
    public boolean isOpenSkyAirSection(int sectionY){
        if(!isAirSection(sectionY))return false;
        var s=sectionAt(sectionY);
        if(s!=null&&(s.light!=null||s.sun!=null))return false;
        return skySourceSectionY(sectionY)==Integer.MIN_VALUE;
    }
    /** Section Y of the nearest section above with sky light data, or {@link Integer#MIN_VALUE} for open sky (15). */
    public int skySourceSectionY(int sectionY){
        int slot=sectionY-(minY>>4)+1;if(slot<0||slot>=skyAbove.length)return Integer.MIN_VALUE;
        int above=skyAbove[slot];return above<0?Integer.MIN_VALUE:(minY>>4)+above-1;
    }
    public String block(int x,int y,int z){
        if(y<minY||y>=minY+height)return "minecraft:air";
        var s=section(y>>4);return s==null||s.states.length==0?"minecraft:air":s.states[index(s.blocks,s.blockBits,s.blockPer,(x&15)+(z&15)*16+(y&15)*256)];
    }
    public String biome(int quartX,int quartY,int quartZ){
        int y=Math.clamp(quartY,minY>>2,((minY+height)>>2)-1);var s=section(y>>2);
        return s==null||s.biomes.length==0?"minecraft:plains":s.biomes[index(s.noise,s.biomeBits,s.biomePer,(quartX&3)+(quartZ&3)*4+(y&3)*16)];
    }
    public int light(int x,int y,int z,boolean sky){
        if(sky&&!this.sky||y<minY)return 0;if(y>=minY+height)return sky?15:0;
        int slot=(y>>4)-(minY>>4)+1;var section=vertical[slot];byte[] data=section==null?null:sky?section.sun:section.light;
        if(data!=null)return nibble(data,(x&15)+(z&15)*16+(y&15)*256);
        if(!sky)return 0;
        // The bottom layer of the nearest lit section above, as the former upward scan returned.
        int above=skyAbove[slot];return above<0?15:nibble(vertical[above].sun,(x&15)+(z&15)*16);
    }
    /** Page-local translation; native data and its palettes remain immutable. No client API dependency. */
    public BlockIds blockIds(java.util.function.ToIntFunction<String> palette){return new BlockIds(palette);}
    public final class BlockIds {
        private final java.util.function.ToIntFunction<String> palette;
        private final int[][] remaps=new int[vertical.length][];
        private final int air;
        private BlockIds(java.util.function.ToIntFunction<String> palette){this.palette=palette;air=palette.applyAsInt("minecraft:air");}
        public int get(int x,int y,int z){
            if(y<minY||y>=minY+height)return air;
            int slot=(y>>4)-(minY>>4)+1;var s=vertical[slot];
            if(s==null||s.states.length==0)return air;
            int[] mapping=remaps[slot];if(mapping==null){mapping=new int[s.states.length];Arrays.fill(mapping,-1);remaps[slot]=mapping;}
            int id=index(s.blocks,s.blockBits,s.blockPer,(x&15)+(z&15)*16+(y&15)*256),mapped=mapping[id];
            if(mapped<0)mapping[id]=mapped=palette.applyAsInt(s.states[id]);return mapped;
        }
    }
    private static int nibble(byte[] bytes,int index){return (bytes[index>>1]>>>((index&1)*4))&15;}
    static int bits(int count,int minimum){return count<=1?0:Math.max(minimum,32-Integer.numberOfLeadingZeros(count-1));}
    static int index(int count,int minimum,long[] words,int index){
        int bits=bits(count,minimum);return index(words,bits,bits==0?0:64/bits,index);
    }
    /** As above with the section's precomputed layout: one division per sample instead of two plus a bit count. */
    private static int index(long[] words,int bits,int per,int index){
        if(bits==0)return 0;int word=index/per;
        return (int)((words[word]>>>((index-word*per)*bits))&((1L<<bits)-1));
    }
    public static final class Section {
        final String[] states,biomes;final long[] blocks,noise;final byte[] light,sun;
        final int blockBits,blockPer,biomeBits,biomePer;
        public static Section dense(String[] blockValues,String[] biomeValues,byte[] light,byte[] sun){
            if(blockValues.length!=4096||biomeValues.length!=64)throw new IllegalArgumentException("Invalid dense section");
            String[] states=new TreeSet<>(List.of(blockValues)).toArray(String[]::new),biomes=new TreeSet<>(List.of(biomeValues)).toArray(String[]::new);
            return new Section(states,pack(blockValues,states,4),biomes,pack(biomeValues,biomes,1),light,sun);
        }
        static Section airDense(String[] biomeValues,byte[] light,byte[] sun){
            if(biomeValues.length!=64)throw new IllegalArgumentException("Invalid dense section");
            String[] biomes=new TreeSet<>(List.of(biomeValues)).toArray(String[]::new);
            return new Section(new String[]{"minecraft:air"},new long[0],biomes,pack(biomeValues,biomes,1),light,sun);
        }
        private static long[] pack(String[] values,String[] palette,int minimum){
            int bits=bits(palette.length,minimum);if(bits==0)return new long[0];int per=64/bits;long[] words=new long[(values.length+per-1)/per];
            for(int i=0;i<values.length;i++)words[i/per]|=(long)Arrays.binarySearch(palette,values[i])<<((i%per)*bits);return words;
        }
        public Section(String[] states,long[] blocks,String[] biomes,long[] noise,byte[] light,byte[] sun){
            validate(states,blocks,4096,4);validate(biomes,noise,64,1);
            if(light!=null&&light.length!=2048||sun!=null&&sun.length!=2048)throw new IllegalArgumentException("Invalid light layer");
            this.states=states.clone();this.blocks=blocks.clone();this.biomes=biomes.clone();this.noise=noise.clone();
            this.light=light==null?null:light.clone();this.sun=sun==null?null:sun.clone();
            blockBits=bits(this.states.length,4);blockPer=blockBits==0?0:64/blockBits;
            biomeBits=bits(this.biomes.length,1);biomePer=biomeBits==0?0:64/biomeBits;
        }
        private Section(String[] states,long[] blocks,String[] biomes,long[] noise,byte[] light,byte[] sun,boolean trusted){
            this.states=states;this.blocks=blocks;this.biomes=biomes;this.noise=noise;this.light=light;this.sun=sun;
            blockBits=bits(this.states.length,4);blockPer=blockBits==0?0:64/blockBits;
            biomeBits=bits(this.biomes.length,1);biomePer=biomeBits==0?0:64/biomeBits;
        }
        /** Internal factory when the caller just allocated every array and validated layout. */
        static Section trusted(String[] states,long[] blocks,String[] biomes,long[] noise,byte[] light,byte[] sun){
            if(states.length>4096||biomes.length>64)throw new IllegalArgumentException("Palette too large");
            if(light!=null&&light.length!=2048||sun!=null&&sun.length!=2048)throw new IllegalArgumentException("Invalid light layer");
            return new Section(states,blocks,biomes,noise,light,sun,true);
        }
        /** Internal factory for freshly decoded untrusted arrays: validates in-place without cloning arrays. */
        static Section validatedOwned(String[] states,long[] blocks,String[] biomes,long[] noise,byte[] light,byte[] sun){
            validate(states,blocks,4096,4);validate(biomes,noise,64,1);
            if(light!=null&&light.length!=2048||sun!=null&&sun.length!=2048)throw new IllegalArgumentException("Invalid light layer");
            return new Section(states,blocks,biomes,noise,light,sun,true);
        }
        private static void validate(String[] palette,long[] data,int count,int minimum){
            if(palette.length>count)throw new IllegalArgumentException("Palette too large");
            for(String key:palette)if(key==null||key.isEmpty()||key.length()>4096)throw new IllegalArgumentException("Invalid palette key");
            int bits=bits(palette.length,minimum),expected=bits==0?0:(count+64/bits-1)/(64/bits);
            if(data.length!=expected)throw new IllegalArgumentException("Invalid packed array");
            int per=bits==0?0:64/bits;
            if(bits>0&&palette.length<(1<<bits)){
                int n=palette.length;
                if(bits==4&&(count&15)==0){
                    if(n<=8){
                        long add=(8L-n)*0x1111111111111111L;
                        for(long word:data){
                            if((word&0x8888888888888888L)!=0L||(((word+add)&0x8888888888888888L)!=0L))
                                throw new IllegalArgumentException("Invalid palette index");
                        }
                    }else{
                        long add=(16L-n)*0x1111111111111111L;
                        for(long word:data){
                            if((((word&0x7777777777777777L)+add)&word&0x8888888888888888L)!=0L)
                                throw new IllegalArgumentException("Invalid palette index");
                        }
                    }
                    return;
                }
                long mask=(1L<<bits)-1;int remaining=count;
                for(long word:data){
                    int entries=Math.min(per,remaining);
                    long v=word;
                    for(int i=0;i<entries;i++){
                        if(((int)(v&mask))>=n)throw new IllegalArgumentException("Invalid palette index");
                        v>>>=bits;
                    }
                    remaining-=entries;
                }
            }
        }
        /** Block palette and its packed indices (vanilla layout: 64/bits values per long, x + z*16 + y*256). */
        public String[] states(){return states.clone();}
        public long[] blockData(){return blocks.clone();}
        /** Immutable shared arrays for trusted internal consumers (never mutate). */
        public String[] statesShared(){return states;}
        public long[] blockDataShared(){return blocks;}
        public int blockBits(){return blockBits;}
        /** Nibble arrays as saved, or null when the save holds no layer for this section. */
        public byte[] blockLight(){return light==null?null:light.clone();}
        public byte[] skyLight(){return sun==null?null:sun.clone();}
        /** Immutable shared nibble arrays for trusted internal consumers (never mutate). */
        public byte[] blockLightShared(){return light;}
        public byte[] skyLightShared(){return sun;}
        public boolean hasBlockLight(){return light!=null;}
        public boolean hasSkyLight(){return sun!=null;}
        /** Returns the single block state name if uniform across the section, or null when mixed. */
        public String uniformState(){return states.length==0?"minecraft:air":(states.length==1?states[0]:null);}
        /** Returns the single biome name if uniform across the section, or null when mixed. */
        public String uniformBiome(){return biomes.length==0?"minecraft:plains":(biomes.length==1?biomes[0]:null);}
        /** Returns 0..15 if the saved light layer is constant, or -1 if absent or non-uniform. */
        public int uniformLightValue(boolean sky){
            byte[] data=sky?sun:light;
            if(data==null)return -1;
            int b0=data[0]&255,first=b0&15;
            if((b0>>>4)!=first)return -1;
            byte expected=(byte)b0;
            for(int i=1;i<data.length;i++)if(data[i]!=expected)return -1;
            return first;
        }
        long bytes(){long size=128+(blocks.length+noise.length)*8L+(light==null?0:2048)+(sun==null?0:2048);
            for(String s:states)size+=64+s.length()*2L;for(String s:biomes)size+=64+s.length()*2L;return size;}
    }
}
