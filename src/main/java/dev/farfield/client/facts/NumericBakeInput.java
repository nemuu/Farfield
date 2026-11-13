package dev.farfield.client.facts;

import dev.farfield.lod.facts.WorldSectionFacts;
import dev.farfield.lod.facts.NumericFactRegistry;
import java.util.List;
import java.util.function.BiPredicate;

/** Worker-local palette IDs and light, including the one-cell face-sampling border. */
final class NumericBakeInput implements AutoCloseable {
    private static final boolean PROFILE_LIGHT=Boolean.getBoolean("farfield.profileBakeCells");
    private static final java.util.concurrent.atomic.LongAdder LIGHT_SAMPLES=new java.util.concurrent.atomic.LongAdder(),UNIFORM_SAMPLES=new java.util.concurrent.atomic.LongAdder();
    static java.util.Map<String,Long> lightSamples(){return java.util.Map.of("cellLightSamples",LIGHT_SAMPLES.sum(),"cellUniformLightSamples",UNIFORM_SAMPLES.sum());}
    static final int UNKNOWN=-1, OUTSIDE=-2, WIDTH=18, PLANE=WIDTH*WIDTH;
    private final int x,z,y,height;
    private final long[] cells;
    private final BakeRegistry.View registry;
    private final List<WorldSectionFacts> sections;
    /** Page-backed views, built on first use when the window came from the cores. */
    private WorldSectionFacts.MappedView[] mapped;
    /** Global biome IDs around the core when the window came from the cores (CapturedNeighborhood.fillBakeWindow). */
    /** farfield.lazyBakeBiomes (default on): a window read from cores fills biomes only when a cell first asks for one. */
    private static final boolean LAZY_BIOMES=Boolean.parseBoolean(System.getProperty("farfield.lazyBakeBiomes","true"));
    private static final java.util.concurrent.atomic.LongAdder BIOME_FILLS=new java.util.concurrent.atomic.LongAdder();
    private int[] plane;private final int planeMargin;
    private final dev.farfield.lod.facts.CapturedNeighborhood direct;private boolean biomesReady;
    private static final java.util.concurrent.atomic.LongAdder DIRECT=new java.util.concurrent.atomic.LongAdder(),PAGED=new java.util.concurrent.atomic.LongAdder();
    static java.util.Map<String,Long> windowStats(){return java.util.Map.of("bakeWindowsDirect",DIRECT.sum(),"bakeWindowsPaged",PAGED.sum(),"bakeWindowBiomeFills",BIOME_FILLS.sum());}
    private final Workspace workspace;
    private boolean closed;
    private static final ThreadLocal<Workspace> WORK=ThreadLocal.withInitial(Workspace::new);
    private static final class Workspace {
        long[] cells=new long[0];boolean active;
        static Workspace acquire(int count){
            var value=WORK.get();if(value.active)value=new Workspace();
            if(value.cells.length<count)value.cells=new long[count];
            value.active=true;return value;
        }
        void release(){active=false;if(cells.length>65536)cells=new long[0];}
    }
    @Override public void close(){if(!closed){closed=true;if(workspace!=null)workspace.release();}}



    NumericBakeInput(List<WorldSectionFacts> sections,boolean litFrontier,BiPredicate<Integer,Integer> known) {
        this(sections,litFrontier,known,Boolean.parseBoolean(System.getProperty("farfield.bulkBakeInput","true")));
    }
    /** Scalar switch is retained for equal-input checks and runtime A/B comparisons. */
    NumericBakeInput(List<WorldSectionFacts> sections,boolean litFrontier,BiPredicate<Integer,Integer> known,boolean bulk) {
        this(sections,litFrontier,known,bulk,null,-1,true);
    }
    NumericBakeInput(List<WorldSectionFacts> sections,boolean litFrontier,BakeRegistry.View registry){this(sections,litFrontier,registry,-1);}
    /**
     * Global IDs. With {@code directMargin} >= 0 and a deferred single section, the window and a biome plane of that
     * margin are read from the cores; the deferred facts are then assembled only if a query leaves both.
     */
    NumericBakeInput(List<WorldSectionFacts> sections,boolean litFrontier,BakeRegistry.View registry,int directMargin){
        this(sections,litFrontier,registry,directMargin,true);
    }
    /** {@code scratch} false: the window is its own array, not this thread's reusable one (it outlives the thread's next bake). */
    NumericBakeInput(List<WorldSectionFacts> sections,boolean litFrontier,BakeRegistry.View registry,int directMargin,boolean scratch){
        this(sections,litFrontier,(section,id)->id>=0&&registry.states()[id]!=null,true,registry,directMargin,scratch);
    }
    private NumericBakeInput(List<WorldSectionFacts> sections,boolean litFrontier,BiPredicate<Integer,Integer> known,boolean bulk,BakeRegistry.View registry,int directMargin,boolean scratch) {
        this.registry=registry;this.sections=sections;
        var direct=registry!=null&&bulk&&directMargin>=0&&sections.size()==1?sections.getFirst().directSource():null;
        if(registry!=null&&direct==null)mapped=mappedViews();
        planeMargin=direct==null?0:directMargin;int side=16+2*planeMargin;
        this.direct=direct;
        var first=sections.getFirst();x=first.key().x()*16;z=first.key().z()*16;y=first.key().originBlockY();
        height=sections.size()*16;int count=(height+2)*PLANE;
        workspace=registry!=null&&scratch&&Boolean.parseBoolean(System.getProperty("farfield.reuseBakeScratch","true"))?Workspace.acquire(count):null;
        cells=workspace==null?new long[count]:workspace.cells;
        if(direct!=null){
            if(LAZY_BIOMES)direct.fillBakeBlocks(registry.facts(),cells);
            else{plane=new int[side*side*16];direct.fillBakeWindow(registry.facts(),cells,plane,planeMargin);biomesReady=true;BIOME_FILLS.increment();}
            DIRECT.increment();
        }else if(registry!=null)PAGED.increment();
        try {
        for(int dy=-1;dy<=height;dy++) {
            int section=sectionIndex(dy),localY=dy-section*16;
            var facts=sections.get(section);
            boolean outside=(long)y+dy<first.dimensionMinY()||(long)y+dy>=(long)first.dimensionMinY()+first.dimensionHeight();
            for(int dz=-1;dz<=16;dz++){
                int row=(dz+1)*WIDTH+(dy+1)*PLANE;
                if(bulk){
                    if(this.direct!=null){} // filled from the cores above
                    else if(mapped==null)facts.copyBakeRow(-1,localY,dz,WIDTH,cells,row);else mapped[section].copyRow(-1,localY,dz,WIDTH,cells,row);
                    if(outside){
                        long light=(long)(first.hasSky()&&(long)y+dy>=first.dimensionMinY()?240:0)<<56;
                        for(int dx=0;dx<WIDTH;dx++)cells[row+dx]=(cells[row+dx]&0x00ffffff00000000L)|Integer.toUnsignedLong(OUTSIDE)|light;
                    }else if(litFrontier){
                        boolean border=localY<0||localY>15||dz<0||dz>15;
                        long light=(long)(first.hasSky()?240:0)<<56;
                        for(int dx=0;dx<WIDTH;dx++){
                            if(!border&&dx!=0&&dx!=WIDTH-1)continue;
                            int id=block(cells[row+dx]);
                            if(id==UNKNOWN||!known.test(section,id))cells[row+dx]=(cells[row+dx]&0x00ffffffffffffffL)|light;
                        }
                    }
                }else for(int dx=-1;dx<=16;dx++){
                    int id=outside?OUTSIDE:facts.blockIdAt(dx,localY,dz),biome=facts.biomeIdAt(dx,localY,dz);
                    int block,sky;
                    if(outside){block=0;sky=first.hasSky()&&(long)y+dy>=first.dimensionMinY()?15:0;}
                    else if(litFrontier&&(dx<0||dx>15||localY<0||localY>15||dz<0||dz>15)&&(id<0||!known.test(section,id))){block=0;sky=first.hasSky()?15:0;}
                    else {block=Math.max(0,facts.blockLightAt(dx,localY,dz));sky=Math.max(0,facts.skyLightAt(dx,localY,dz));}
                    cells[row+dx+1]=Integer.toUnsignedLong(id)|((long)(biome<0?0xffffff:biome)<<32)|((long)(block|sky<<4)<<56);
                }
            }
        }
        }catch(RuntimeException|Error failure){close();throw failure;}
    }
    int sectionIndex(int localY){return Math.clamp(localY>>4,0,height/16-1);}
    int index(int worldX,int worldY,int worldZ) {
        long dx=(long)worldX-x+1,dy=(long)worldY-y+1,dz=(long)worldZ-z+1;
        return dx<0||dx>=WIDTH||dz<0||dz>=WIDTH||dy<0||dy>=height+2?-1:(int)(dx+dz*WIDTH+dy*PLANE);
    }
    static int coreIndex(int x,int y,int z){return x+1+(z+1)*WIDTH+(y+1)*PLANE;}
    long combinedLight(int index,int emission,boolean full){
        if(PROFILE_LIGHT&&(index&63)==0){
            LIGHT_SAMPLES.increment();int center=light(cells[index]);
            if(((center^light(cells[index-1]))|(center^light(cells[index+1]))|(center^light(cells[index-PLANE]))
                    |(center^light(cells[index+PLANE]))|(center^light(cells[index-WIDTH]))|(center^light(cells[index+WIDTH])))==0)UNIFORM_SAMPLES.increment();
        }
        return CellLight.combine(light(cells[index]),light(cells[index-1]),light(cells[index+1]),
                light(cells[index-PLANE]),light(cells[index+PLANE]),light(cells[index-WIDTH]),light(cells[index+WIDTH]),emission,full);
    }
    long cell(int index){return cells[index];}
    /** The window itself (read-only by contract): what the bake kernel reads. */
    long[] cells(){return cells;}
    int sectionAt(int worldY){return sectionIndex(worldY-y);}
    boolean global(){return registry!=null;}
    net.minecraft.world.level.block.state.BlockState[] states(){return registry.states();}
    net.minecraft.world.level.block.state.BlockState state(int id){return id<0?null:registry.states()[id];}
    net.minecraft.world.level.biome.Biome resolvedBiome(int id){return id<0?null:registry.biomes()[id];}
    long mappedSample(int section,int x,int y,int z){if(mapped==null)mapped=mappedViews();return mapped[section].sample(x,y,z);}
    private WorldSectionFacts.MappedView[] mappedViews(){return sections.stream().map(facts->facts.mappedView(registry.facts())).toArray(WorldSectionFacts.MappedView[]::new);}
    /** The window cell's biome ID (negative: none), filling the window's biomes first if they are still pending. */
    int biomeAt(int index){ensureBiomes();return biome(cells[index]);}
    private void ensureBiomes(){
        if(direct==null||biomesReady)return;
        int side=16+2*planeMargin;plane=new int[side*side*16];
        direct.fillBakeBiomes(registry.facts(),cells,plane,planeMargin);biomesReady=true;BIOME_FILLS.increment();
    }
    /** The plane's global biome ID at a world position (negative: none), or Integer.MIN_VALUE outside the plane. */
    int planeBiome(int worldX,int worldY,int worldZ){
        ensureBiomes();
        if(plane==null)return Integer.MIN_VALUE;
        int side=16+2*planeMargin;long dx=(long)worldX-x+planeMargin,dz=(long)worldZ-z+planeMargin,dy=(long)worldY-y;
        return dx<0||dx>=side||dz<0||dz>=side||dy<0||dy>=16?Integer.MIN_VALUE:plane[(int)(dx+dz*side+dy*side*side)];
    }
    static int block(long cell){return NumericFactRegistry.block(cell);}
    static int biome(long cell){return NumericFactRegistry.biome(cell);}
    static int light(long cell){return NumericFactRegistry.light(cell);}
}
