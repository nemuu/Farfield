package dev.farfield.lod;

import java.util.Arrays;
import java.util.Objects;
import java.util.TreeSet;

/** Greedily merges exposed faces of equal color, independently of the game's rendering backend. */
public final class TileMesher {
    private static final int MAX_VERTICES = 16_777_212;
    private static final int[][] NEIGHBORS = {
            {-1, 0, 0}, {1, 0, 0}, {0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}
    };
    private static final int[] FACE_BRIGHTNESS = {153, 153, 128, 255, 204, 204};
    private static final int[] TRIANGLE_CORNERS = {0, 1, 2, 0, 2, 3};
    private static final int[][][] FACE_CORNERS = {
            {{0, 0, 0}, {0, 0, 1}, {0, 1, 1}, {0, 1, 0}},
            {{1, 0, 1}, {1, 0, 0}, {1, 1, 0}, {1, 1, 1}},
            {{0, 0, 1}, {0, 0, 0}, {1, 0, 0}, {1, 0, 1}},
            {{0, 1, 0}, {0, 1, 1}, {1, 1, 1}, {1, 1, 0}},
            {{1, 0, 0}, {0, 0, 0}, {0, 1, 0}, {1, 1, 0}},
            {{0, 0, 1}, {1, 0, 1}, {1, 1, 1}, {0, 1, 1}}
    };

    private TileMesher() {}

    /**
     * farfield.coarsePatches (default off): mesh the full-resolution surface patches CoarseSurfaces keeps in
     * level 1-2 tiles. They replaced nearly every surface cell (any cell the terrain surface cuts), so a level 2
     * node carried thousands of unmerged quads at distances where a cell is about a pixel. Off, coarse tiles mesh
     * their proxy cells like any other level; stored tiles are unchanged. Production meshing applies this through
     * {@link #meshSource}; the meshing functions themselves still mesh any patches they are given.
     */
    public static final boolean COARSE_PATCHES=Boolean.getBoolean("farfield.coarsePatches");
    /** The tile as meshed: coarse tiles without their surface patches unless farfield.coarsePatches is set. */
    public static VoxelTile meshSource(VoxelTile tile){
        if(COARSE_PATCHES||tile.cellSize()<=1||!tile.hasDetails()&&tile.detailMesh().quadCount()==0)return tile;
        return tile.withSurfacePatches(new int[0],QuadMesh.empty());
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);
    /** Bench only (single thread): nanos of {palette setup, solid channel, fluid channel, finish, solid masks}. */
    static long[] PHASES;

    /** Conservative output bound without face extraction or allocating a copied voxel array. */
    public static long maximumQuadCount(VoxelTile tile) {
        long count=tile.detailMesh().quadCount();
        int cells=tile.width()*tile.height()*tile.depth();
        for(int i=0;i<cells;i++)if(tile.colorAt(i)!=0&&!tile.isDetailedCell(i))count+=6;
        if(tile.hasFluid())count+=maximumQuadCount(tile.fluid());
        return Math.min(count,QuadMesh.MAX_QUADS);
    }
    private static final java.util.function.BooleanSupplier NEVER_CANCELLED = () -> false;

    /** Emits packed greedy quads directly, without creating expanded positions or vertex colors. */
    public static QuadMesh quads(VoxelTile tile) { return quads(tile, NEVER_CANCELLED); }

    /** Reusable 16³ unit-cell buffer for building {@link QuadMesh} directly from ID sections without allocating a {@link VoxelTile}. */
    public static final class Grid16 {
        final long[] solidApp=new long[4096],solidFaces=new long[4096];
        final int[] solidMeta=new int[4096];
        final long[] fluidApp=new long[4096],fluidFaces=new long[4096];
        final int[] fluidMeta=new int[4096];
        final long[] cover=new long[VoxelTile.BOUNDARY_COVER_WORDS];
        byte[] fluidDrops;
        boolean hasCover,hasFluid;
        int scale=1;
        String[] keys=new String[64];
        int keyCount=1;
        final it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap<String> keyIds=new it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap<>();
        int[] emptyMasks=new int[64];
        boolean hasTranslucentSolid;

        public Grid16(){keys[0]="";keyIds.defaultReturnValue(-1);keyIds.put("",0);}
        public void reset(){reset(1);}
        public void reset(int scale){
            this.scale=scale;
            Arrays.fill(solidApp,0L);
            if(hasCover){Arrays.fill(cover,0L);hasCover=false;}
            fluidDrops=null;hasFluid=false;hasTranslucentSolid=false;keyCount=1;keys[0]="";keyIds.clear();keyIds.put("",0);
        }
        public void setFluidDrops(byte[] drops){this.fluidDrops=drops;}
        public int bindMaterial(String key){
            if(key==null||key.isEmpty())return 0;
            int limit=Math.min(keyCount,8);
            for(int i=1;i<limit;i++)if(keys[i]==key)return i;
            int existing=keyIds.getInt(key);if(existing>=0)return existing;
            int id=keyCount++;
            if(id==keys.length)keys=Arrays.copyOf(keys,keys.length*2);
            keys[id]=key;keyIds.put(key,id);return id;
        }
        public void setSolid(int index,int color,int materialId,int tint,int layer,int occlusion,int ownLight,long faces){
            solidApp[index]=Integer.toUnsignedLong(0xff000000|color)|((long)tint<<32);
            solidMeta[index]=materialId|((ownLight&255)<<16)|(layer<<24)|((occlusion&63)<<26);
            solidFaces[index]=faces;
            if((layer&3)==2)hasTranslucentSolid=true;
        }
        /** Minimal solid entry for a cell occluded on all six faces: keeps presence, layer and occlusion for neighbor checks. */
        public void setSolidOccluded(int index,int layer,int occlusion){
            solidApp[index]=0xff000000L;
            solidMeta[index]=(layer<<24)|((occlusion&63)<<26);
        }
        public void setFluid(int index,int color,int materialId,int tint,int layer,int occlusion,int ownLight,long faces){
            if(!hasFluid){Arrays.fill(fluidApp,0L);hasFluid=true;}
            fluidApp[index]=Integer.toUnsignedLong(0xff000000|color)|((long)tint<<32);
            fluidMeta[index]=materialId|((ownLight&255)<<16)|(layer<<24)|((occlusion&63)<<26);
            fluidFaces[index]=faces;
        }
        public void continuesFluid(int index,int face){fluidMeta[index]|=1<<(26+face);}
        public void setBoundaryCover(int face,int x,int y,int z){
            int bit=VoxelTile.boundaryIndex(face,x,y,z);cover[bit>>>6]|=1L<<bit;hasCover=true;
        }
        public VoxelTile toVoxelTile(int chunkX,int chunkZ,int minY){
            var solidBuilder=new VoxelTile.Builder(4096);
            var sKeys=new java.util.ArrayList<String>(keyCount);var sIds=new int[keyCount];Arrays.fill(sIds,-1);
            sKeys.add("");sIds[0]=0;
            for(int i=0;i<4096;i++){
                if((int)solidApp[i]==0)continue;
                int m=solidMeta[i],rawMat=m&65535,local=sIds[rawMat];
                if(local<0){sIds[rawMat]=local=sKeys.size();sKeys.add(keys[rawMat]);}
                solidBuilder.setPacked(i,solidApp[i],(m&~65535)|local,solidFaces[i]);
            }
            var tile=solidBuilder.build(chunkX,chunkZ,minY,16,16,16,scale,sKeys.toArray(String[]::new),new int[0],QuadMesh.empty());
            if(hasFluid){
                var fluidBuilder=new VoxelTile.Builder(4096);
                var fKeys=new java.util.ArrayList<String>(keyCount);var fIds=new int[keyCount];Arrays.fill(fIds,-1);
                fKeys.add("");fIds[0]=0;boolean anyFluid=false;
                for(int i=0;i<4096;i++){
                    if((int)fluidApp[i]==0)continue;
                    anyFluid=true;
                    int m=fluidMeta[i],rawMat=m&65535,local=fIds[rawMat];
                    if(local<0){fIds[rawMat]=local=fKeys.size();fKeys.add(keys[rawMat]);}
                    fluidBuilder.setPacked(i,fluidApp[i],(m&~65535)|local,fluidFaces[i]);
                }
                if(anyFluid){
                    var fluidTile=fluidBuilder.build(chunkX,chunkZ,minY,16,16,16,scale,fKeys.toArray(String[]::new),new int[0],QuadMesh.empty());
                    if(fluidDrops!=null)fluidTile=fluidTile.withTopDrops(fluidDrops);
                    tile=tile.withFluid(fluidTile);
                }
            }
            return hasCover?tile.withBoundaryCover(cover):tile;
        }
    }

    public static boolean usesGridBoundaryCover(){return boundaryCulling&&(!boundaryCoverEverUsed||BOUNDARY_COVER.get()==null);}

    /** Directly meshes a populated 16³ unit-cell grid, byte-identical to {@link #quads(VoxelTile)}. */
    public static QuadMesh quadsFromGrid(Grid16 grid){return quadsFromGrid(grid,NEVER_CANCELLED);}
    public static QuadMesh quadsFromGrid(Grid16 grid,java.util.function.BooleanSupplier cancelled){
        Objects.requireNonNull(grid,"grid");Objects.requireNonNull(cancelled,"cancelled");
        if(!Boolean.parseBoolean(System.getProperty("farfield.compactCpuGeometry","true")))return quads(grid.toVoxelTile(0,0,0),cancelled);
        String[] sorted=Arrays.copyOf(grid.keys,grid.keyCount);
        Arrays.sort(sorted,1,sorted.length);
        int[] remap=new int[grid.keyCount];
        for(int i=1;i<grid.keyCount;i++)remap[i]=Arrays.binarySearch(sorted,1,sorted.length,grid.keys[i]);
        Scratch scratch=SCRATCH.get();
        if(grid.emptyMasks.length<grid.keyCount)grid.emptyMasks=new int[Math.max(grid.keyCount,grid.emptyMasks.length*2)];
        Arrays.fill(grid.emptyMasks,0,grid.keyCount,-1);
        EmptyFaces source=emptyFaceCulling?emptyFaces:null;
        try{
            scratch.reset(0);
            if(scratch.reusable==null)scratch.reusable=new CompactQuadSource.Builder(sorted);else scratch.reusable.reset(sorted);
            scratch.direct=scratch.reusable;
            scratch.buildGrid16SolidMasks(grid,source,cancelled);
            mergeGrid16Channel(grid.solidApp,grid.solidMeta,grid.solidFaces,null,remap,scratch,grid.scale,cancelled);
            int solid=scratch.direct.count;
            if(grid.hasFluid){
                scratch.buildGrid16FluidMasks(grid,source,cancelled);
                mergeGrid16Channel(grid.fluidApp,grid.fluidMeta,grid.fluidFaces,grid.fluidDrops,remap,scratch,grid.scale,cancelled);
                scratch.direct.fillNormals=solid>0&&scratch.direct.count>solid;
            }
            checkCancelled(cancelled);
            return scratch.direct.finish().spatiallyOrderTranslucent();
        }finally{scratch.direct=null;if(scratch.reusable!=null)scratch.reusable.clearAndTrim();scratch.trim();}
    }
    private static void mergeGrid16Channel(long[] app,int[] meta,long[] facesLight,byte[] drops,int[] remap,Scratch out,int scale,java.util.function.BooleanSupplier cancelled){
        long[] sliceKeys=out.sliceKeys;
        int[] sliceDropKeys=out.sliceDropKeys;
        for(int face=0;face<6;face++){
            int sm=out.sliceMasks[face];
            if(sm==0)continue;
            int axis=face/2,uAxis=(axis+1)%3,vAxis=(axis+2)%3;
            int du=uAxis==0?1:uAxis==1?256:16,dv=vAxis==0?1:vAxis==1?256:16,ds=axis==0?1:axis==1?256:16;
            long[] rows=out.faces[face];
            boolean checkDrops=drops!=null&&face!=2;
            while(sm!=0){
                int slice=Integer.numberOfTrailingZeros(sm);sm&=sm-1;
                checkCancelled(cancelled);
                int sliceCell=slice*ds,rowBase=slice*16;
                int vMask=0;
                for(int v=0;v<16;v++){
                    long bits=rows[rowBase+v];if(bits==0)continue;
                    vMask|=1<<v;
                    int vOff=v*16,vCell=sliceCell+v*dv;
                    while(bits!=0){
                        int u=Long.numberOfTrailingZeros(bits);bits&=bits-1;
                        int cell=vCell+u*du,idx=vOff+u;
                        sliceKeys[idx]=gridSurfaceKey(app,meta,facesLight,cell,face);
                        if(checkDrops){
                            int d=Byte.toUnsignedInt(drops[cell]);
                            sliceDropKeys[idx]=face==3?d:(d==0?0:(d<<8)|(cell>>>8));
                        }
                    }
                }
                int vm=vMask;
                while(vm!=0){
                    int v=Integer.numberOfTrailingZeros(vm);vm&=vm-1;
                    int row=rowBase+v,vOff=v*16;
                    while(true){
                        long active=rows[row];if(active==0)break;
                        int u=Long.numberOfTrailingZeros(active),idx=vOff+u;
                        long surface=sliceKeys[idx];
                        int spanU=1;
                        if(checkDrops){
                            int dk=sliceDropKeys[idx];
                            while(u+spanU<16&&(active&(1L<<(u+spanU)))!=0&&surface==sliceKeys[vOff+u+spanU]&&dk==sliceDropKeys[vOff+u+spanU])spanU++;
                            long range=((1L<<spanU)-1)<<u;
                            int spanV=1;
                            rowsLoop:while(v+spanV<16){
                                if((rows[row+spanV]&range)!=range)break;
                                int nextBase=(v+spanV)*16+u;
                                for(int offset=0;offset<spanU;offset++){
                                    int nextIdx=nextBase+offset;
                                    if(surface!=sliceKeys[nextIdx]||dk!=sliceDropKeys[nextIdx])break rowsLoop;
                                }
                                spanV++;
                            }
                            emitMergedQuad(app,meta,facesLight,remap,out,face,slice,u,v,spanU,spanV,sliceCell+u*du+v*dv,scale,face==3?dk:(dk>>>8));
                            for(int y=0;y<spanV;y++)rows[row+y]&=~range;
                        }else{
                            while(u+spanU<16&&(active&(1L<<(u+spanU)))!=0&&surface==sliceKeys[vOff+u+spanU])spanU++;
                            long range=((1L<<spanU)-1)<<u;
                            int spanV=1;
                            rowsLoop:while(v+spanV<16){
                                if((rows[row+spanV]&range)!=range)break;
                                int nextBase=(v+spanV)*16+u;
                                for(int offset=0;offset<spanU;offset++)if(surface!=sliceKeys[nextBase+offset])break rowsLoop;
                                spanV++;
                            }
                            emitMergedQuad(app,meta,facesLight,remap,out,face,slice,u,v,spanU,spanV,sliceCell+u*du+v*dv,scale,0);
                            for(int y=0;y<spanV;y++)rows[row+y]&=~range;
                        }
                    }
                }
            }
        }
    }
    private static void emitMergedQuad(long[] app,int[] meta,long[] facesLight,int[] remap,Scratch out,
            int face,int slice,int u,int v,int spanU,int spanV,int cell,int scale,int drop){
        int m=meta[cell],mat=remap[m&65535],fl=(int)(facesLight[cell]>>>(face*8))&255;
        int packedMeta=mat|(fl<<16)|(face<<24)|(((m>>>24)&3)<<27);
        int color=mat==0?shade((int)app[cell],FACE_BRIGHTNESS[face]):(int)(app[cell]>>>32);
        if(drop>0){
            int axis=face/2,uAxis=(axis+1)%3;
            long x16=(long)(axis==0?slice+(face&1):uAxis==0?u:v)*scale*16;
            long y16=(long)(axis==1?slice+(face&1):uAxis==1?u:v)*scale*16;
            long z16=(long)(axis==2?slice+(face&1):uAxis==2?u:v)*scale*16;
            long su16=(long)spanU*scale*16,sv16=(long)spanV*scale*16;
            boolean emit=true;
            if(face==3)y16-=(long)drop*16;
            else if(axis==0){su16-=(long)drop*16;emit=su16>0;}
            else if(axis==2){sv16-=(long)drop*16;emit=sv16>0;}
            if(emit)out.direct.rectangleFixed(face,x16,y16,z16,su16,sv16,packedMeta,color,0);
        }else{
            out.direct.rectangle(face,slice,u,v,spanU,spanV,scale,packedMeta,color,0);
        }
    }
    private static long gridSurfaceKey(long[] app,int[] meta,long[] facesLight,int cell,int face){
        int m=meta[cell],mat=m&65535;
        int value=mat==0?(int)app[cell]:VoxelTile.MERGE_IGNORE_TINT?0:(int)(app[cell]>>>32);
        int light=VoxelTile.MERGE_IGNORE_LIGHT?0:(int)(facesLight[cell]>>>(face*8))&255;
        return Integer.toUnsignedLong(value)|((long)((m&0x0300ffff)|(light<<16))<<32);
    }

    /** Cancellation is checked between slices, never from an individual surface comparison. */
    public static QuadMesh quads(VoxelTile tile, java.util.function.BooleanSupplier cancelled) {
        Objects.requireNonNull(tile, "tile"); Objects.requireNonNull(cancelled, "cancelled");
        if(Boolean.parseBoolean(System.getProperty("farfield.compactCpuGeometry","true")))return directQuads(tile,cancelled);
        QuadMesh solid = quadsChannel(tile, tile, cancelled);
        QuadMesh combined = tile.hasFluid() ? merge(solid, quadsChannel(tile.fluid(), tile, cancelled)) : solid;
        checkCancelled(cancelled);
        return combined.spatiallyOrderTranslucent();
    }

    /**
     * Measurement only (farfield.exposureCensus): for a 16³ channel, {occupied cells, cells with a visible face, visible
     * faces, marked cells, marked cells with a visible face}, from the same visibility masks the mesher merges. For a fluid
     * channel the solid owner's occlusion of fluid faces is not applied (an upper bound).
     */
    public static long[] exposureCensus(VoxelTile tile,long[] marked){
        var out=new long[5];
        if(tile.width()!=16||tile.height()!=16||tile.depth()!=16)return out;
        BoundaryCover localCover=localBoundaryCover();
        Scratch scratch=SCRATCH.get();
        scratch.empty.begin(tile,emptyFaceCulling?emptyFaces:null);
        scratch.buildMasks(tile,localCover,localCover==null&&boundaryCulling&&tile.hasBoundaryCover(),NEVER_CANCELLED);
        long[] exposed=new long[64];
        for(int f=0;f<6;f++){
            long[] rows=scratch.faces[f];
            for(int slice=0;slice<16;slice++)for(int v=0;v<16;v++){
                long bits=rows[slice*16+v];
                while(bits!=0){
                    int u=Long.numberOfTrailingZeros(bits);bits&=bits-1;out[2]++;
                    int x=f/2==0?slice:f/2==1?v:u,y=f/2==0?u:f/2==1?slice:v,z=f/2==0?v:f/2==1?u:slice;
                    int cell=x+z*16+y*256;exposed[cell>>>6]|=1L<<cell;
                }
            }
        }
        for(int cell=0;cell<4096;cell++){
            if(tile.colorAt(cell)==0||tile.isDetailedCell(cell))continue;
            out[0]++;boolean visible=(exposed[cell>>>6]&(1L<<cell))!=0;if(visible)out[1]++;
            if(marked!=null&&(marked[cell>>>6]&(1L<<cell))!=0){out[3]++;if(visible)out[4]++;}
        }
        return out;
    }

    /** Array-based control used by differential and allocation diagnostics. */
    public static QuadMesh quadsReference(VoxelTile tile){
        QuadMesh solid=quadsChannel(tile,tile,NEVER_CANCELLED);
        return (tile.hasFluid()?merge(solid,quadsChannel(tile.fluid(),tile,NEVER_CANCELLED)):solid).spatiallyOrderTranslucent();
    }
    private static void collectKeys(VoxelTile tile,TreeSet<String> keys){
        for(int i=0;i<tile.materialKeyCount();i++)keys.add(tile.materialKeyAt(i));
        var details=tile.detailMesh();for(int i=0;i<details.materialKeyCount();i++)keys.add(details.materialKeyAt(i));
    }
    private static int[] remap(VoxelTile tile,String[] palette){
        int[] result=new int[tile.materialKeyCount()];for(int i=1;i<result.length;i++)result[i]=Arrays.binarySearch(palette,tile.materialKeyAt(i));return result;
    }
    private static void appendDetails(CompactQuadSource.Builder builder,QuadMesh details,String[] palette){
        int[] remap=new int[details.materialKeyCount()];for(int i=1;i<remap.length;i++)remap[i]=Arrays.binarySearch(palette,details.materialKeyAt(i));builder.append(details,remap);
    }
    private static QuadMesh directQuads(VoxelTile tile,java.util.function.BooleanSupplier cancelled){
        var keys=new TreeSet<String>();collectKeys(tile,keys);if(tile.hasFluid())collectKeys(tile.fluid(),keys);
        // Pathological palettes may contain more unused keys than fit a local material token.
        if(keys.size()>VoxelTile.MAX_MATERIALS)return quadsReference(tile);
        String[] palette=keys.toArray(String[]::new);Scratch scratch=SCRATCH.get();
        long t0=PHASES!=null?System.nanoTime():0;
        try{
            scratch.reset(0);
            if(scratch.reusable==null)scratch.reusable=new CompactQuadSource.Builder(palette);else scratch.reusable.reset(palette);
            scratch.direct=scratch.reusable;scratch.remap=remap(tile,palette);
            long t1=PHASES!=null?System.nanoTime():0;
            packedRectangles(tile,tile,scratch,cancelled);appendDetails(scratch.direct,tile.detailMesh(),palette);
            long t2=PHASES!=null?System.nanoTime():0;
            int solid=scratch.direct.count;
            if(tile.hasFluid()){
                var fluid=tile.fluid();scratch.remap=remap(fluid,palette);
                packedRectangles(fluid,tile,scratch,cancelled);appendDetails(scratch.direct,fluid.detailMesh(),palette);
                scratch.direct.fillNormals=solid>0&&scratch.direct.count>solid;
            }
            long t3=PHASES!=null?System.nanoTime():0;
            checkCancelled(cancelled);var result=scratch.direct.finish().spatiallyOrderTranslucent();
            if(PHASES!=null){long t4=System.nanoTime();PHASES[0]+=t1-t0;PHASES[1]+=t2-t1;PHASES[2]+=t3-t2;PHASES[3]+=t4-t3;PHASES[4]+=scratch.maskNanos;scratch.maskNanos=0;}
            return result;
        }finally{scratch.direct=null;scratch.remap=null;if(scratch.reusable!=null)scratch.reusable.clearAndTrim();scratch.trim();}
    }

    private static void checkCancelled(java.util.function.BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException("Obsolete terrain mesh");
    }

    private static QuadMesh quadsChannel(VoxelTile tile, VoxelTile owner, java.util.function.BooleanSupplier cancelled) {
        Scratch scratch = SCRATCH.get();
        try {
            scratch.reset(tile.materialKeyCount());
            packedRectangles(tile, owner, scratch, cancelled);
            int count = scratch.count;
            QuadMesh details = tile.detailMesh();
            int total = Math.addExact(count, details.quadCount());
            if (total > QuadMesh.MAX_QUADS) throw new IllegalArgumentException("Tile produces too many quads: " + total);
            var used = new TreeSet<String>(); used.add("");
            for (int i = 1; i < tile.materialKeyCount(); i++) if (scratch.used[i]) used.add(tile.materialKeyAt(i));
            for (int q = 0; q < details.quadCount(); q++) used.add(details.materialKeyAt(details.materialId(q)));
            if (used.size() > VoxelTile.MAX_MATERIALS) throw new IllegalArgumentException("Combined mesh palette exceeds limit");
            String[] keys = used.toArray(String[]::new);
            int[] remap = new int[tile.materialKeyCount()];
            for (int i = 1; i < remap.length; i++) if (scratch.used[i]) remap[i] = Arrays.binarySearch(keys, tile.materialKeyAt(i));
            int[] words = Arrays.copyOf(scratch.words, total * QuadMesh.WORDS_PER_QUAD);
            for (int q = 0; q < count; q++) { int at = q * 8 + 6; words[at] = (words[at] & 0xffff0000) | remap[words[at] & 65535]; }
            int[] detailRemap = new int[details.materialKeyCount()];
            for (int i = 1; i < detailRemap.length; i++) detailRemap[i] = Arrays.binarySearch(keys, details.materialKeyAt(i));
            for (int q = 0; q < details.quadCount(); q++) {
                int at = (count + q) * 8;
                for (int i = 0; i < 8; i++) words[at + i] = details.wordAt(q * 8 + i);
                words[at + 6] = (words[at + 6] & 0xffff0000) | detailRemap[words[at + 6] & 65535];
            }
            int[] attributes = details.quadCount() == 0 && !scratch.lit ? new int[0] : new int[total * QuadMesh.CORNER_WORDS];
            if (scratch.lit) for (int q = 0; q < count; q++) if ((words[q * 8 + 6] & QuadMesh.COARSE_LIGHT_FLAG) != 0) {
                Arrays.fill(attributes, q * 5, q * 5 + 4, words[q * 8 + 7]);
                attributes[q * 5 + 4] = scratch.lights[q];
            }
            for (int q = 0; q < details.quadCount(); q++) details.copyCornerAttributes(q, attributes, count + q);
            return QuadMesh.takeOwnership(words, total, keys, attributes);
        } finally { scratch.trim(); }
    }

    private static QuadMesh merge(QuadMesh first, QuadMesh second) {
        if (second.quadCount() == 0) return first;
        if (first.quadCount() == 0) return second;
        int count = Math.addExact(first.quadCount(), second.quadCount());
        if (count > QuadMesh.MAX_QUADS) throw new IllegalArgumentException("Combined solid/fluid geometry exceeds limit");
        var keys = new TreeSet<String>();
        for (int i=0;i<first.materialKeyCount();i++) keys.add(first.materialKeyAt(i));
        for (int i=0;i<second.materialKeyCount();i++) keys.add(second.materialKeyAt(i));
        if (keys.size() > VoxelTile.MAX_MATERIALS) throw new IllegalArgumentException("Combined solid/fluid palette exceeds limit");
        String[] palette = keys.toArray(String[]::new);
        int[] words = new int[count * 8];
        int[] attributes = first.hasCornerAttributes() || second.hasCornerAttributes() ? new int[count * 5] : new int[0];
        int base = 0;
        for (QuadMesh mesh : new QuadMesh[]{first, second}) {
            int[] remap = new int[mesh.materialKeyCount()];
            for (int i=1;i<remap.length;i++) remap[i]=Arrays.binarySearch(palette,mesh.materialKeyAt(i));
            for (int q=0;q<mesh.quadCount();q++) {
                int at=(base+q)*8;
                for (int i=0;i<8;i++) words[at+i]=mesh.wordAt(q*8+i);
                words[at+6]=(words[at+6]&0xffff0000)|remap[words[at+6]&65535];
                if(attributes.length!=0)mesh.copyCornerAttributes(q,attributes,base+q);
            }
            base+=mesh.quadCount();
        }
        return QuadMesh.takeOwnership(words,count,palette,attributes);
    }

    /** The bit path changes candidate enumeration, not greedy order or surface equivalence. */
    private static void packedRectangles(VoxelTile tile, VoxelTile owner, Scratch out,
                                         java.util.function.BooleanSupplier cancelled) {
        BoundaryCover localCover=localBoundaryCover();
        boolean useTileCover=localCover==null&&boundaryCulling&&tile.hasBoundaryCover();
        out.empty.begin(tile,emptyFaceCulling?emptyFaces:null);
        var surfaces=tile.surfaceView();
        // Candidate faces as bit rows (bit u of row slice*size(vAxis)+v); the greedy merge below is the same for bit rows
        // and for the per-cell mask (lowest u first, extended while the next cell is a candidate with an equal key).
        boolean bits=tile.width()<=64 && tile.height()<=64 && tile.depth()<=64;
        if(bits){long m=PHASES!=null?System.nanoTime():0;if(tile==owner)out.buildMasks(tile,localCover,useTileCover,cancelled);else out.buildChannelMasks(tile,owner,localCover,useTileCover,cancelled);if(PHASES!=null)out.maskNanos+=System.nanoTime()-m;}
        for(int face=0;face<6;face++) {
            int axis=face/2,uAxis=(axis+1)%3,vAxis=(axis+2)%3;
            int width=axisSize(tile,uAxis),height=axisSize(tile,vAxis);
            int du=uAxis==0?1:uAxis==1?tile.width()*tile.depth():tile.width();
            int dv=vAxis==0?1:vAxis==1?tile.width()*tile.depth():tile.width();
            int ds=axis==0?1:axis==1?tile.width()*tile.depth():tile.width();
            if(!bits && out.mask.length<width*height)out.mask=new int[width*height];
            for(int slice=0;slice<axisSize(tile,axis);slice++) {
                checkCancelled(cancelled);
                if(!bits)for(int v=0;v<height;v++)for(int u=0;u<width;u++) {
                    int x=axis==0?slice:uAxis==0?u:v,y=axis==1?slice:uAxis==1?u:v,z=axis==2?slice:uAxis==2?u:v;
                    int cell=slice*ds+u*du+v*dv;
                    out.mask[u+v*width]=!owner.isDetailedCell(cell)&&tile.colorAt(cell)!=0&&!out.empty.isEmptyFace(tile.materialIdAt(cell),face)
                            &&!solidOccludesFluid(tile,owner,cell,face)&&exposedMaterial(tile,owner,localCover,useTileCover,x,y,z,cell,face)?cell+1:0;
                }
                long[] rows=out.faces[face];
                for(int v=0;v<height;v++)for(int u=0;u<width;) {
                    int row=slice*height+v,cell;
                    if(bits) {
                        long active=rows[row];if(active==0)break;
                        u=Long.numberOfTrailingZeros(active);cell=slice*ds+u*du+v*dv;
                    } else {cell=out.mask[u+v*width]-1;if(cell<0){u++;continue;}}
                    long surface=surfaces.key(cell,face);
                    int spanU=1;
                    while(u+spanU<width){
                        int next=bits?((rows[row]&(1L<<(u+spanU)))!=0?cell+spanU*du:-1):out.mask[u+spanU+v*width]-1;
                        if(!sameSurfaceKey(surfaces,surface,next,face)||!compatibleDrop(tile,face,cell,next))break;
                        spanU++;
                    }
                    long range=spanU==64?-1L:((1L<<spanU)-1)<<u;
                    int spanV=1;
                    rowsLoop:while(v+spanV<height) {
                        if(bits && (rows[row+spanV]&range)!=range)break;
                        for(int offset=0;offset<spanU;offset++){
                            int next=bits?cell+offset*du+spanV*dv:out.mask[u+offset+(v+spanV)*width]-1;
                            if(!sameSurfaceKey(surfaces,surface,next,face)||!compatibleDrop(tile,face,cell,next))break rowsLoop;
                        }
                        spanV++;
                    }
                    out.emit(tile,owner,localCover,useTileCover,face,slice,u,v,spanU,spanV,cell,surfaces);
                    if(MESH_STATS&&tile.cellSize()==1){meshStat(face,spanU*spanV,u==0||v==0||u+spanU==width||v+spanV==height,tile.layerAt(cell));
                        int material=tile.materialIdAt(cell);if(material!=0)materialStat(tile.materialKeys()[material],face,spanU*spanV);}
                    for(int y=0;y<spanV;y++) {
                        if(bits)rows[row+y]&=~range;
                        else Arrays.fill(out.mask,u+(v+y)*width,u+(v+y)*width+spanU,0);
                    }
                    u+=spanU;
                }
            }
        }
    }

    /**
     * Measurement only (farfield.meshStats): L0 quads by face, by area (1, 2-3, 4-15, 16-63, 64+), touching the tile edge,
     * and by layer (0 opaque, 1 cutout, 2 translucent).
     */
    static final boolean MESH_STATS=Boolean.getBoolean("farfield.meshStats");
    private static final java.util.concurrent.atomic.LongAdder[] STATS=new java.util.concurrent.atomic.LongAdder[6+5+1+3+1];
    static{for(int i=0;i<STATS.length;i++)STATS[i]=new java.util.concurrent.atomic.LongAdder();}
    private static void meshStat(int face,int area,boolean edge,int layer){
        STATS[face].increment();STATS[6+(area==1?0:area<4?1:area<16?2:area<64?3:4)].increment();if(edge)STATS[11].increment();
        STATS[12+Math.min(layer,2)].increment();STATS[15].add(area);
    }
    private static final java.util.concurrent.ConcurrentHashMap<String,long[]> MATERIAL_STATS=new java.util.concurrent.ConcurrentHashMap<>();
    /** Per material key and face: {quads, single-cell quads, cells}. */
    private static void materialStat(String key,int face,int area){
        if(MATERIAL_STATS.size()>200000)return;
        long[] values=MATERIAL_STATS.computeIfAbsent(key+"|"+face,ignored->new long[3]);
        synchronized(values){values[0]++;if(area==1)values[1]++;values[2]+=area;}
    }
    /** Snapshot of per-material counts (measurement only, farfield.meshStats). */
    public static java.util.Map<String,long[]> materialStats(){
        var out=new java.util.HashMap<String,long[]>();
        MATERIAL_STATS.forEach((key,values)->{synchronized(values){out.put(key,values.clone());}});return out;
    }
    public static java.util.Map<String,Long> meshStats(){
        String[] names={"faceW","faceE","faceDown","faceUp","faceN","faceS","area1","area2to3","area4to15","area16to63","area64plus","edge","opaque","cutout","translucent","areaSum"};
        var out=new java.util.LinkedHashMap<String,Long>();for(int i=0;i<names.length;i++)out.put(names[i],STATS[i].sum());return out;
    }
    /** Thread-owned buffers, with a fixed retention ceiling even after a pathological tile. */
    private static final class Scratch {
        final EmptyMasks empty=new EmptyMasks();
        int[] words=new int[2048],lights=new int[256],mask=new int[0];
        boolean[] used=new boolean[0]; boolean lit; int count;
        CompactQuadSource.Builder direct,reusable;int[] remap;
        final long[][] faces=new long[6][],occlusion=new long[6][];
        long[] occupied=new long[0];
        final long[] sliceKeys=new long[256];
        final int[] sliceDropKeys=new int[256];
        final int[] sliceMasks=new int[6];
        long maskNanos;
        byte[] blockers=new byte[0];long[] media=new long[0];
        /**
         * Candidate rows of a channel meshed under another owner (the fluid channel under its solid tile): the per-cell
         * test of the mask path, evaluated for occupied cells only (it is false for an empty one).
         */
        void buildChannelMasks(VoxelTile tile,VoxelTile owner,BoundaryCover localCover,boolean useTileCover,java.util.function.BooleanSupplier cancelled){
            int w=tile.width(),h=tile.height(),d=tile.depth();
            for(int f=0;f<6;f++){
                int planeRows=axisSize(tile,f/2)*axisSize(tile,(f/2+2)%3);
                if(faces[f]==null||faces[f].length<planeRows)faces[f]=new long[planeRows];else Arrays.fill(faces[f],0,planeRows,0L);
            }
            long[] appearance=tile.packedCells().appearance;int[] metadata=tile.packedCells().metadata;boolean ownerDetails=owner.detailCellCount()!=0;
            int n=w*h*d;
            // Without owner details, exposedMaterial toward an in-tile neighbour is false when the owner covers that
            // neighbour's facing side (solidOccludesFluid), the neighbour fluid occludes it, or both are the same
            // translucent medium (layer 2, equal material, equal colour for material 0). Those faces skip the full test.
            boolean filter=!ownerDetails&&owner.width()==w&&owner.height()==h&&owner.depth()==d;
            if(filter){
                if(blockers.length<n){blockers=new byte[n];media=new long[n];}
                long[] ownerAppearance=owner.packedCells().appearance;int[] ownerMetadata=owner.packedCells().metadata;
                for(int i=0;i<n;i++){
                    int solid=(int)ownerAppearance[i]!=0?ownerMetadata[i]>>>26:0,fluid=(int)appearance[i]!=0?metadata[i]>>>26:0;
                    blockers[i]=(byte)(solid|((int)appearance[i]!=0?fluid:0));
                    int layer=(metadata[i]>>>24)&3,material=metadata[i]&65535;
                    media[i]=(int)appearance[i]==0||layer!=2?-1-i:material!=0?material:(1L<<40)|Integer.toUnsignedLong((int)appearance[i]);
                }
            }
            int plane=w*d;
            for(int y=0;y<h;y++){
                checkCancelled(cancelled);
                for(int z=0;z<d;z++)for(int x=0;x<w;x++){
                    int cell=x+z*w+y*w*d;
                    if((int)appearance[cell]==0||ownerDetails&&owner.isDetailedCell(cell))continue;
                    int mat=metadata[cell]&65535;
                    for(int f=0;f<6;f++){
                        if(filter){
                            int other=switch(f){case 0->x>0?cell-1:-1;case 1->x+1<w?cell+1:-1;case 2->y>0?cell-plane:-1;case 3->y+1<h?cell+plane:-1;case 4->z>0?cell-w:-1;default->z+1<d?cell+w:-1;};
                            if(other>=0&&((blockers[other]>>>(f^1)&1)!=0||media[other]==media[cell]))continue;
                        }
                        if(empty.isEmptyFace(mat,f)||solidOccludesFluid(tile,owner,cell,f)||!exposedMaterial(tile,owner,localCover,useTileCover,x,y,z,cell,f))continue;
                        int slice=f/2==0?x:f/2==1?y:z,u=f/2==0?y:f/2==1?z:x,v=f/2==0?z:f/2==1?x:y;
                        faces[f][slice*axisSize(tile,(f/2+2)%3)+v]|=1L<<u;
                    }
                }
            }
        }
        void reset(int materials){count=0;lit=false;if(used.length<materials)used=new boolean[materials];else Arrays.fill(used,0,materials,false);}
        void trim(){if(words.length>65536)words=new int[2048];if(lights.length>8192)lights=new int[256];if(mask.length>65536)mask=new int[0];}
        void emit(VoxelTile tile,VoxelTile owner,BoundaryCover localCover,boolean useTileCover,int face,int slice,int u,int v,int spanU,int spanV,int cell,VoxelTile.SurfaceView surfaces) {
            int scale=tile.cellSize(),drop=tile.topDropAt(cell);
            int axis=face/2,uAxis=(axis+1)%3;
            long x16=(long)(axis==0?slice+(face&1):uAxis==0?u:v)*scale*16;
            long y16=(long)(axis==1?slice+(face&1):uAxis==1?u:v)*scale*16;
            long z16=(long)(axis==2?slice+(face&1):uAxis==2?u:v)*scale*16;
            long su16=(long)spanU*scale*16,sv16=(long)spanV*scale*16;
            if(drop>0){
                if(face==3)y16-=(long)drop*16;
                else if(axis==0){su16-=(long)drop*16;if(su16<=0)return;}
                else if(axis==2){sv16-=(long)drop*16;if(sv16<=0)return;}
            }
            if(direct!=null){
                int material=tile.materialIdAt(cell),faceLight=surfaces.light(cell,face);
                int meta=remap[material]|faceLight<<16|face<<24|tile.layerAt(cell)<<27,light=0;
                if(scale>1&&material!=0){int sampled=cornerLights(tile,owner,surfaces,localCover,useTileCover,face,slice,u,v,spanU,spanV);if(lightRange(sampled)>1){meta|=QuadMesh.COARSE_LIGHT_FLAG;light=sampled;}}
                int color=material==0?shade(tile.colorAt(cell),FACE_BRIGHTNESS[face]):tile.tintAt(cell);
                direct.rectangleFixed(face,x16,y16,z16,su16,sv16,meta,color,light);return;
            }
            if(count>=QuadMesh.MAX_QUADS)throw new IllegalArgumentException("Tile produces too many quads");
            if((count+1)*8>words.length)words=Arrays.copyOf(words,Math.min(QuadMesh.MAX_QUADS*8,Math.max((count+1)*8,words.length*2)));
            int material=tile.materialIdAt(cell);used[material]=true;
            int color=material==0?shade(tile.colorAt(cell),FACE_BRIGHTNESS[face]):tile.tintAt(cell);
            writeRectangleFixed(words,count,face,x16,y16,z16,su16,sv16,material,surfaces.light(cell,face),tile.layerAt(cell),color);
            if(scale>1 && material!=0) {
                int light=cornerLights(tile,owner,surfaces,localCover,useTileCover,face,slice,u,v,spanU,spanV);
                if(lightRange(light)>1) {
                    if(count>=lights.length)lights=Arrays.copyOf(lights,Math.max(count+1,lights.length*2));
                    words[count*8+6]|=QuadMesh.COARSE_LIGHT_FLAG;lights[count]=light;lit=true;
                }
            }
            count++;
        }
        void buildMasks(VoxelTile tile,BoundaryCover localCover,boolean useTileCover,java.util.function.BooleanSupplier cancelled) {
            int w=tile.width(),h=tile.height(),d=tile.depth(),size=h*d;
            if(occupied.length<size)occupied=new long[size];else Arrays.fill(occupied,0,size,0L);
            for(int f=0;f<6;f++) {
                if(occlusion[f]==null||occlusion[f].length<size)occlusion[f]=new long[size];else Arrays.fill(occlusion[f],0,size,0L);
                int planeRows=axisSize(tile,f/2)*axisSize(tile,(f/2+2)%3);
                if(faces[f]==null||faces[f].length<planeRows)faces[f]=new long[planeRows];else Arrays.fill(faces[f],0,planeRows,0L);
            }
            boolean details=tile.detailCellCount()!=0;
            var packed=tile.packedCells();long[] appearance=packed.appearance;int[] metadata=packed.metadata;
            long[] o0=occlusion[0],o1=occlusion[1],o2=occlusion[2],o3=occlusion[3],o4=occlusion[4],o5=occlusion[5];
            for(int y=0;y<h;y++) {
                checkCancelled(cancelled);
                for(int z=0;z<d;z++){
                    int row=z+y*d,base=row*w;long rowOccupied=0,r0=0,r1=0,r2=0,r3=0,r4=0,r5=0;
                    for(int x=0;x<w;x++) {
                        int cell=base+x;
                        // colorAt and occlusionAt read these words (PackedVoxelCells.color/occlusion).
                        if((int)appearance[cell]==0||details&&tile.isDetailedCell(cell))continue;
                        long bit=1L<<x;int obstruction=metadata[cell]>>>26;rowOccupied|=bit;
                        r0|=(long)(obstruction&1)<<x;r1|=(long)((obstruction>>>1)&1)<<x;r2|=(long)((obstruction>>>2)&1)<<x;
                        r3|=(long)((obstruction>>>3)&1)<<x;r4|=(long)((obstruction>>>4)&1)<<x;r5|=(long)((obstruction>>>5)&1)<<x;
                    }
                    occupied[row]=rowOccupied;o0[row]=r0;o1[row]=r1;o2[row]=r2;o3[row]=r3;o4[row]=r4;o5[row]=r5;
                }
            }
            boolean hasCover=localCover!=null||useTileCover;
            for(int f=0;f<6;f++)for(int y=0;y<h;y++)for(int z=0;z<d;z++) {
                int row=z+y*d;
                long hidden=switch(f) {
                    case 0 -> occlusion[1][row]<<1;
                    case 1 -> occlusion[0][row]>>>1;
                    case 2 -> y==0?0:occlusion[3][row-d];
                    case 3 -> y+1==h?0:occlusion[2][row+d];
                    case 4 -> z==0?0:occlusion[5][row-1];
                    default -> z+1==d?0:occlusion[4][row+1];
                };
                // coveredBoundary is 0 off the boundary rows of faces 2-5; skip the call there.
                if(hasCover&&(f<2||f==2&&y==0||f==3&&y+1==h||f==4&&z==0||f==5&&z+1==d))hidden|=coveredBoundary(localCover,tile,f,y,z,w,h,d);
                long visible=occupied[row]&~hidden;
                while(visible!=0) {
                    int x=Long.numberOfTrailingZeros(visible);visible&=visible-1;
                    int cell=x+row*w,m=metadata[cell];
                    if(((m>>>24)&3)==2&&!exposedMaterial(tile,tile,localCover,useTileCover,x,y,z,cell,f))continue;
                    if(empty.isEmptyFace(m&65535,f))continue;
                    int slice=f/2==0?x:f/2==1?y:z;
                    int u=f/2==0?y:f/2==1?z:x;
                    int v=f/2==0?z:f/2==1?x:y;
                    faces[f][slice*axisSize(tile,(f/2+2)%3)+v]|=1L<<u;
                }
            }
        }
        private static int gridEmptyMask(Grid16 grid,EmptyFaces source,int mat){
            if(source==null||mat==0)return 0;
            int mask=grid.emptyMasks[mat];
            if(mask<0)grid.emptyMasks[mat]=mask=source.mask(grid.keys[mat])&63;
            return mask;
        }
        void buildGrid16SolidMasks(Grid16 grid,EmptyFaces emptySource,java.util.function.BooleanSupplier cancelled){
            if(occupied.length<256)occupied=new long[256];else Arrays.fill(occupied,0,256,0L);
            for(int f=0;f<6;f++){
                if(occlusion[f]==null||occlusion[f].length<256)occlusion[f]=new long[256];else Arrays.fill(occlusion[f],0,256,0L);
                if(faces[f]==null||faces[f].length<256)faces[f]=new long[256];else Arrays.fill(faces[f],0,256,0L);
                sliceMasks[f]=0;
            }
            long[] app=grid.solidApp;int[] meta=grid.solidMeta;
            long[] o0=occlusion[0],o1=occlusion[1],o2=occlusion[2],o3=occlusion[3],o4=occlusion[4],o5=occlusion[5];
            for(int y=0;y<16;y++){
                checkCancelled(cancelled);
                for(int z=0;z<16;z++){
                    int row=z+y*16,base=row*16;long rowOccupied=0,r0=0,r1=0,r2=0,r3=0,r4=0,r5=0;
                    for(int x=0;x<16;x++){
                        int cell=base+x;
                        if((int)app[cell]==0)continue;
                        long bit=1L<<x;int obstruction=meta[cell]>>>26;rowOccupied|=bit;
                        r0|=(long)(obstruction&1)<<x;r1|=(long)((obstruction>>>1)&1)<<x;r2|=(long)((obstruction>>>2)&1)<<x;
                        r3|=(long)((obstruction>>>3)&1)<<x;r4|=(long)((obstruction>>>4)&1)<<x;r5|=(long)((obstruction>>>5)&1)<<x;
                    }
                    occupied[row]=rowOccupied;o0[row]=r0;o1[row]=r1;o2[row]=r2;o3[row]=r3;o4[row]=r4;o5[row]=r5;
                }
            }
            BoundaryCover localCover=localBoundaryCover();
            boolean useCover=grid.hasCover&&boundaryCulling&&localCover==null;
            boolean checkTrans=grid.hasTranslucentSolid;
            for(int f=0;f<6;f++){
                int sm=0;long[] fRows=faces[f];
                for(int y=0;y<16;y++)for(int z=0;z<16;z++){
                    int row=z+y*16;
                    long occRow=occupied[row];
                    if(occRow==0L)continue;
                    long hidden=switch(f){
                        case 0 -> o1[row]<<1;
                        case 1 -> o0[row]>>>1;
                        case 2 -> y==0?0:o3[row-16];
                        case 3 -> y==15?0:o2[row+16];
                        case 4 -> z==0?0:o5[row-1];
                        default -> z==15?0:o4[row+1];
                    };
                    if(localCover!=null&&(f<2||f==2&&y==0||f==3&&y==15||f==4&&z==0||f==5&&z==15))hidden|=coveredBoundary(localCover,null,f,y,z,16,16,16);
                    else if(useCover&&(f<2||f==2&&y==0||f==3&&y==15||f==4&&z==0||f==5&&z==15)){
                        if(f==0){int bit=VoxelTile.boundaryIndex(0,0,y,z);if((grid.cover[bit>>>6]&(1L<<bit))!=0)hidden|=1L;}
                        else if(f==1){int bit=VoxelTile.boundaryIndex(1,15,y,z);if((grid.cover[bit>>>6]&(1L<<bit))!=0)hidden|=1L<<15;}
                        else for(int x=0;x<16;x++){int bit=VoxelTile.boundaryIndex(f,x,y,z);if((grid.cover[bit>>>6]&(1L<<bit))!=0)hidden|=1L<<x;}
                    }
                    long visible=occRow&~hidden;
                    while(visible!=0){
                        int x=Long.numberOfTrailingZeros(visible);visible&=visible-1;
                        int cell=x+row*16,m=meta[cell];
                        if(checkTrans&&((m>>>24)&3)==2&&!exposedSolid16(app,meta,x,y,z,cell,f))continue;
                        if((gridEmptyMask(grid,emptySource,m&65535)&(1<<f))!=0)continue;
                        int slice=f/2==0?x:f/2==1?y:z,u=f/2==0?y:f/2==1?z:x,v=f/2==0?z:f/2==1?x:y;
                        fRows[slice*16+v]|=1L<<u;
                        sm|=1<<slice;
                    }
                }
                sliceMasks[f]=sm;
            }
        }
        private static boolean exposedSolid16(long[] app,int[] meta,int x,int y,int z,int cell,int face){
            int[] step=NEIGHBORS[face];int nx=x+step[0],ny=y+step[1],nz=z+step[2];
            if((nx|ny|nz)<0||nx>=16||ny>=16||nz>=16)return true;
            int other=nx+nz*16+ny*256;
            if((int)app[other]==0)return true;
            int om=meta[other];
            if(((om>>>26)&(1<<(face^1)))!=0)return false;
            return ((om>>>24)&3)!=2||(meta[cell]&65535)!=(om&65535)||((meta[cell]&65535)==0&&(int)app[cell]!=(int)app[other]);
        }
        void buildGrid16FluidMasks(Grid16 grid,EmptyFaces emptySource,java.util.function.BooleanSupplier cancelled){
            for(int f=0;f<6;f++){
                if(faces[f]==null||faces[f].length<256)faces[f]=new long[256];else Arrays.fill(faces[f],0,256,0L);
                sliceMasks[f]=0;
            }
            long[] app=grid.fluidApp,solidApp=grid.solidApp;int[] meta=grid.fluidMeta,solidMeta=grid.solidMeta;
            for(int y=0;y<16;y++){
                checkCancelled(cancelled);
                for(int z=0;z<16;z++)for(int x=0;x<16;x++){
                    int cell=x+z*16+y*256;
                    if((int)app[cell]==0)continue;
                    int m=meta[cell],mat=m&65535;
                    int emptyMask=gridEmptyMask(grid,emptySource,mat);
                    for(int f=0;f<6;f++){
                        if((emptyMask&(1<<f))!=0)continue;
                        if((int)solidApp[cell]!=0&&((solidMeta[cell]>>>26)&(1<<f))!=0)continue;
                        int[] step=NEIGHBORS[f];int nx=x+step[0],ny=y+step[1],nz=z+step[2];
                        if((nx|ny|nz)<0||nx>=16||ny>=16||nz>=16){
                            if(!(!FLUID_SEAMS||f==3&&((m>>>29)&1)==0))continue;
                        }else{
                            int other=nx+nz*16+ny*256;
                            if((int)solidApp[other]!=0&&((solidMeta[other]>>>26)&(1<<(f^1)))!=0)continue;
                            if((int)app[other]!=0){
                                int om=meta[other];
                                if(((om>>>26)&(1<<(f^1)))!=0)continue;
                                if(((m>>>24)&3)==2&&((om>>>24)&3)==2&&(m&65535)==(om&65535)&&((m&65535)!=0||(int)app[cell]==(int)app[other]))continue;
                            }
                        }
                        int slice=f/2==0?x:f/2==1?y:z,u=f/2==0?y:f/2==1?z:x,v=f/2==0?z:f/2==1?x:y;
                        faces[f][slice*16+v]|=1L<<u;
                        sliceMasks[f]|=1<<slice;
                    }
                }
            }
        }
    }

    public static boolean fluidSeamsEnabled(){return FLUID_SEAMS;}
    public static int shadeFaceColor(int unshadedColor,int face){return shade(0xff000000|unshadedColor,FACE_BRIGHTNESS[face]);}
    public static long binarySurfaceKey(int mat,int unshadedColor,int tint,int layer,int faceLight){
        int value=mat==0?(0xff000000|unshadedColor):(VoxelTile.MERGE_IGNORE_TINT?0:tint);
        int light=VoxelTile.MERGE_IGNORE_LIGHT?0:faceLight;
        return Integer.toUnsignedLong(value)|((long)(mat|(light<<16)|((layer&3)<<24))<<32);
    }

    /**
     * Thread-local binary meshing scratch shared by direct L0 (16³ & 32³) and coarse ID meshing without allocating
     * {@link Grid16} or {@link VoxelTile}. Uses the exact same greedy order and merging rules as {@link #quadsFromGrid}.
     */
    public static final class BinaryIdContext {
        public static final int MAX_SIDE=32,MAX_PAD=34;
        public final long[] present=new long[MAX_PAD*MAX_PAD];
        public final long[][] occ=new long[6][MAX_PAD*MAX_PAD];
        public final long[] emptyNeighbors=new long[MAX_PAD*MAX_PAD];
        public final long[] fluidRows=new long[MAX_SIDE*MAX_SIDE];
        public final long[] domFluidRows=new long[MAX_SIDE*MAX_SIDE];
        public final long[][] faces=new long[6][MAX_SIDE*MAX_SIDE];
        public final int[] faceSliceMask=new int[6];
        public final long[] sliceKeys=new long[MAX_SIDE*MAX_SIDE];
        public final int[] sliceMetas=new int[MAX_SIDE*MAX_SIDE];
        public final int[] sliceColors=new int[MAX_SIDE*MAX_SIDE];
        public final int[] sliceDropKeys=new int[MAX_SIDE*MAX_SIDE];
        private String[] keys=new String[64];
        private int keyCount=1;
        private final it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap<String> keyIds=new it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap<>();
        private int[] emptyMasks=new int[64];
        private EmptyFaces emptySource;
        private int scale=1,solidQuadCount;
        private final CompactQuadSource.Builder builder=new CompactQuadSource.Builder(new String[]{""});

        public BinaryIdContext(){
            keys[0]="";keyIds.defaultReturnValue(-1);keyIds.put("",0);
        }

        public void reset(int side,int scale,boolean clearEmptyNeighbors){
            this.scale=scale;this.solidQuadCount=0;
            this.emptySource=emptyFaceCulling?emptyFaces:null;
            int padRows=(side+2)*(side+2),planeRows=side*side;
            Arrays.fill(present,0,padRows,0L);
            for(int f=0;f<6;f++){
                Arrays.fill(occ[f],0,padRows,0L);
                Arrays.fill(faces[f],0,planeRows,0L);
                faceSliceMask[f]=0;
            }
            if(clearEmptyNeighbors)Arrays.fill(emptyNeighbors,0,padRows,0L);
            Arrays.fill(fluidRows,0,planeRows,0L);
            Arrays.fill(domFluidRows,0,planeRows,0L);
            keyCount=1;keys[0]="";keyIds.clear();keyIds.put("",0);emptyMasks[0]=0;
            builder.reset(keys,1);
        }

        public void beginFluid(int side){
            solidQuadCount=builder.count;
            int planeRows=side*side;
            for(int f=0;f<6;f++){Arrays.fill(faces[f],0,planeRows,0L);faceSliceMask[f]=0;}
        }

        public int bindMaterial(String key){
            if(key==null||key.isEmpty())return 0;
            int limit=Math.min(keyCount,8);
            for(int i=1;i<limit;i++)if(keys[i]==key)return i;
            int existing=keyIds.getInt(key);if(existing>=0)return existing;
            int id=keyCount++;
            if(id==keys.length){keys=Arrays.copyOf(keys,keys.length*2);emptyMasks=Arrays.copyOf(emptyMasks,keys.length);}
            keys[id]=key;keyIds.put(key,id);emptyMasks[id]=-1;return id;
        }

        public String materialKey(int mat){return keys[mat];}

        public boolean isEmptyFace(int mat,int face){
            EmptyFaces source=emptySource;
            if(source==null||mat==0)return false;
            int mask=emptyMasks[mat];
            if(mask<0)emptyMasks[mat]=mask=source.mask(keys[mat])&63;
            return (mask&(1<<face))!=0;
        }

        public void mergeSlice(int side,int face,int slice,int vMask,boolean hasDrops){
            long[] rows=faces[face];
            int rowBase=slice*side;
            int axis=face/2,uAxis=(axis+1)%3;
            builder.syncPalette(keys,keyCount);
            boolean checkDrops=hasDrops&&face!=2;
            int vm=vMask;
            while(vm!=0){
                int v=Integer.numberOfTrailingZeros(vm);vm&=vm-1;
                int row=rowBase+v,vOff=v*side;
                long active=rows[row];
                if(active==0L)continue;
                if(checkDrops){
                    while(active!=0L){
                        int u=Long.numberOfTrailingZeros(active),idx=vOff+u;
                        long surface=sliceKeys[idx];
                        int dk=sliceDropKeys[idx];
                        int maxRunU=Long.numberOfTrailingZeros(~(active>>>u));
                        int spanU=1;
                        while(spanU<maxRunU&&surface==sliceKeys[idx+spanU]&&dk==sliceDropKeys[idx+spanU])spanU++;
                        long range=((1L<<spanU)-1L)<<u;
                        int spanV=1;
                        rowsLoop:while(v+spanV<side){
                            if((rows[row+spanV]&range)!=range)break;
                            int nextBase=(v+spanV)*side+u;
                            for(int offset=0;offset<spanU;offset++){
                                int nextIdx=nextBase+offset;
                                if(surface!=sliceKeys[nextIdx]||dk!=sliceDropKeys[nextIdx])break rowsLoop;
                            }
                            spanV++;
                        }
                        int drop=face==3?dk:(dk>>>8);
                        if(drop>0){
                            long x16=(long)(axis==0?slice+(face&1):uAxis==0?u:v)*scale*16;
                            long y16=(long)(axis==1?slice+(face&1):uAxis==1?u:v)*scale*16;
                            long z16=(long)(axis==2?slice+(face&1):uAxis==2?u:v)*scale*16;
                            long su16=(long)spanU*scale*16,sv16=(long)spanV*scale*16;
                            boolean emit=true;
                            if(face==3)y16-=(long)drop*16;
                            else if(axis==0){su16-=(long)drop*16;emit=su16>0;}
                            else if(axis==2){sv16-=(long)drop*16;emit=sv16>0;}
                            if(emit)builder.rectangleFixed(face,x16,y16,z16,su16,sv16,sliceMetas[idx],sliceColors[idx],0);
                        }else{
                            builder.rectangle(face,slice,u,v,spanU,spanV,scale,sliceMetas[idx],sliceColors[idx],0);
                        }
                        active&=~range;
                        for(int y=1;y<spanV;y++)rows[row+y]&=~range;
                    }
                    rows[row]=0L;
                }else{
                    while(active!=0L){
                        int u=Long.numberOfTrailingZeros(active),idx=vOff+u;
                        long surface=sliceKeys[idx];
                        int maxRunU=Long.numberOfTrailingZeros(~(active>>>u));
                        int spanU=1;
                        while(spanU<maxRunU&&surface==sliceKeys[idx+spanU])spanU++;
                        long range=((1L<<spanU)-1L)<<u;
                        int spanV=1;
                        if(spanU==1){
                            int nextIdx=idx+side;
                            while(v+spanV<side&&(rows[row+spanV]&range)!=0L&&surface==sliceKeys[nextIdx]){
                                spanV++;nextIdx+=side;
                            }
                        }else{
                            rowsLoop:while(v+spanV<side){
                                if((rows[row+spanV]&range)!=range)break;
                                int nextBase=(v+spanV)*side+u;
                                for(int offset=0;offset<spanU;offset++)if(surface!=sliceKeys[nextBase+offset])break rowsLoop;
                                spanV++;
                            }
                        }
                        builder.rectangle(face,slice,u,v,spanU,spanV,scale,sliceMetas[idx],sliceColors[idx],0);
                        active&=~range;
                        for(int y=1;y<spanV;y++)rows[row+y]&=~range;
                    }
                    rows[row]=0L;
                }
            }
        }

        public QuadMesh finish(boolean hasFluid){
            if(hasFluid&&solidQuadCount>0&&builder.count>solidQuadCount)builder.fillNormals=true;
            builder.syncPalette(keys,keyCount);
            return builder.finish(true).spatiallyOrderTranslucent();
        }
    }

    /** Average exposed surface cells around each vertex; keep the uniform fast path for tiny differences. */
    private static int cornerLights(VoxelTile tile,VoxelTile owner,VoxelTile.SurfaceView surfaces,BoundaryCover localCover,boolean useTileCover,
                                    int face,int slice,int u,int v,int spanU,int spanV) {
        int axis=face/2,uAxis=(axis+1)%3,vAxis=(axis+2)%3;
        int w=tile.width(),h=tile.height(),d=tile.depth(),plane=w*d;
        int uSize=uAxis==0?w:uAxis==1?h:d,vSize=vAxis==0?w:vAxis==1?h:d;
        int axisLimit=axis==0?w:axis==1?h:d;
        int ds=axis==0?1:axis==1?plane:w,du=uAxis==0?1:uAxis==1?plane:w,dv=vAxis==0?1:vAxis==1?plane:w;
        int sliceBase=slice*ds;
        boolean atBoundary=(face&1)==0?slice==0:slice+1==axisLimit;
        int oppFace=face^1,oppBit=1<<oppFace,stepOffset=((face&1)==0?-1:1)*ds;
        boolean sameTile=tile==owner,hasDetails=owner.detailCellCount()!=0;
        long[] app=tile.packedCells().appearance;int[] meta=tile.packedCells().metadata;
        int packed=0;
        for(int corner=0;corner<4;corner++) {
            int[] point=FACE_CORNERS[face][corner];
            int vertexU=u+(point[uAxis]==0?0:spanU),vertexV=v+(point[vAxis]==0?0:spanV);
            int block=0,sky=0,samples=0;
            for(int dvOff=-1;dvOff<=0;dvOff++) {
                int sv=vertexV+dvOff;
                if(sv<0||sv>=vSize)continue;
                int vBase=sliceBase+sv*dv;
                for(int duOff=-1;duOff<=0;duOff++) {
                    int su=vertexU+duOff;
                    if(su<0||su>=uSize)continue;
                    int index=vBase+su*du;
                    if((int)app[index]==0||(hasDetails&&owner.isDetailedCell(index)))continue;
                    boolean exposed;
                    if(atBoundary){
                        if(!sameTile)exposed=!FLUID_SEAMS||(face==3&&(meta[index]>>>29&1)==0);
                        else if(localCover!=null||useTileCover){
                            int x=axis==0?slice:uAxis==0?su:sv,y=axis==1?slice:uAxis==1?su:sv,z=axis==2?slice:uAxis==2?su:sv;
                            exposed=localCover!=null?!localCover.covers(face,x,y,z):!tile.boundaryCovered(face,x,y,z);
                        }else exposed=true;
                    }else{
                        int other=index+stepOffset;
                        if(hasDetails&&owner.isDetailedCell(other))exposed=true;
                        else if(!sameTile&&solidOccludesFluid(tile,owner,other,oppFace))exposed=false;
                        else if((int)app[other]==0)exposed=true;
                        else if(((meta[other]>>>26)&oppBit)!=0)exposed=false;
                        else{
                            int ms=meta[index],mo=meta[other];
                            exposed=((ms>>>24)&3)!=2||((mo>>>24)&3)!=2
                                    ||(ms&65535)!=(mo&65535)
                                    ||((ms&65535)==0&&(int)app[index]!=(int)app[other]);
                        }
                    }
                    if(!exposed)continue;
                    int light=surfaces.light(index,face);block+=light&15;sky+=(light>>>4)&15;samples++;
                }
            }
            if(samples==0) {
                int centerU=Math.clamp(vertexU==u+spanU?vertexU-1:vertexU,0,uSize-1);
                int centerV=Math.clamp(vertexV==v+spanV?vertexV-1:vertexV,0,vSize-1);
                int fallback=surfaces.light(sliceBase+centerU*du+centerV*dv,face);block=fallback&15;sky=(fallback>>>4)&15;samples=1;
            }
            packed|=((Math.round((float)block/samples)&15)|((Math.round((float)sky/samples)&15)<<4))<<(corner*8);
        }
        return packed;
    }

    private static int axisSize(VoxelTile tile,int axis) {return axis==0?tile.width():axis==1?tile.height():tile.depth();}
    private static int lightRange(int packed) {
        int minBlock=15,maxBlock=0,minSky=15,maxSky=0;
        for(int corner=0;corner<4;corner++) {
            int light=(packed>>>(corner*8))&255;
            minBlock=Math.min(minBlock,light&15);maxBlock=Math.max(maxBlock,light&15);
            minSky=Math.min(minSky,light>>>4);maxSky=Math.max(maxSky,light>>>4);
        }
        return Math.max(maxBlock-minBlock,maxSky-minSky);
    }

    private static boolean sameSurfaceKey(VoxelTile.SurfaceView surfaces,long surface,int other,int face){
        return other>=0&&surface==surfaces.key(other,face);
    }
    private static boolean compatibleDrop(VoxelTile tile,int face,int cell,int other){
        if(!tile.hasTopDrops()||face==2||other<0)return true;
        int d0=tile.topDropAt(cell),d1=tile.topDropAt(other);
        if(face==3)return d0==d1;
        return (d0==0&&d1==0)||(d0==d1&&cell/(tile.width()*tile.depth())==other/(tile.width()*tile.depth()));
    }

    /**
     * farfield.fluidSeams: a fluid body continues across the sides and the floor of its tile, so those translucent
     * faces would stack inside it; its top edge is a surface unless the bake marked the same fluid above.
     * Default on: under classic transparency the stacked walls show as a dark grid at grazing angles.
     */
    private static final boolean FLUID_SEAMS = Boolean.parseBoolean(System.getProperty("farfield.fluidSeams","true"));
    private static boolean boundaryExposed(VoxelTile tile, VoxelTile detailOwner, int index, int face) {
        if (tile == detailOwner) {
            var local = localBoundaryCover();
            if (local == null && !(boundaryCulling && tile.hasBoundaryCover())) return true;
            int x = index % tile.width(), z = index / tile.width() % tile.depth(), y = index / (tile.width() * tile.depth());
            return local != null ? !local.covers(face, x, y, z) : !tile.boundaryCovered(face, x, y, z);
        }
        return !FLUID_SEAMS || face == 3 && (tile.occlusionAt(index) & 8) == 0;
    }
    private static boolean boundaryExposed(VoxelTile tile, VoxelTile detailOwner, BoundaryCover localCover, boolean useTileCover, int index, int face) {
        if (tile == detailOwner) {
            if (localCover == null && !useTileCover) return true;
            int x = index % tile.width(), z = index / tile.width() % tile.depth(), y = index / (tile.width() * tile.depth());
            return localCover != null ? !localCover.covers(face, x, y, z) : !tile.boundaryCovered(face, x, y, z);
        }
        return !FLUID_SEAMS || face == 3 && (tile.occlusionAt(index) & 8) == 0;
    }
    /**
     * Whether the block across a solid-channel tile boundary fully covers that face (a full opaque face of the
     * neighbouring leaf). Without one, every boundary face is drawn. Set per thread around a mesh call.
     */
    @FunctionalInterface public interface BoundaryCover { boolean covers(int face, int x, int y, int z); }
    /**
     * Faces a material draws nothing on (a projected model whose projection on that face is empty: the shader discards
     * every fragment). Supplied by the client from resolved materials; returns a six-bit face mask, 0 when unknown.
     */
    @FunctionalInterface public interface EmptyFaces { int mask(String materialKey); }
    private static volatile EmptyFaces emptyFaces;
    /** farfield.emptyFaceCulling (default on): skip faces a material draws nothing on. */
    static boolean emptyFaceCulling = !"false".equalsIgnoreCase(System.getProperty("farfield.emptyFaceCulling"));
    public static boolean emptyFaceCullingEnabled(){return emptyFaceCulling;}
    public static void emptyFaces(EmptyFaces source) { emptyFaces = source; }
    /** Every material key a mesh of {@code tile} can use (both channels and their details); measurement dumps. */
    public static java.util.Set<String> meshKeys(VoxelTile tile) { var keys=new TreeSet<String>(); collectKeys(tile,keys); if(tile.hasFluid())collectKeys(tile.fluid(),keys); return keys; }
    /** The installed empty-face mask of a material key (0 without a source); measurement dumps record it. */
    public static int emptyFaceMask(String materialKey) { var source = emptyFaces; return source == null || materialKey == null || materialKey.isEmpty() ? 0 : source.mask(materialKey); }
    private static final class EmptyMasks {
        VoxelTile tile; EmptyFaces source; boolean active; int[] masks = new int[64];
        void begin(VoxelTile t, EmptyFaces src) {
            tile = t; source = src; active = src != null;
            if (!active) return;
            int count = t.materialKeyCount();
            if (masks.length < count) masks = new int[Math.max(count, masks.length * 2)];
            Arrays.fill(masks, 0, count, -1);
        }
        boolean isEmptyFace(int material, int face) {
            if (!active || material == 0) return false;
            int mask = masks[material];
            if (mask < 0) masks[material] = mask = source.mask(tile.materialKeyAt(material)) & 63;
            return (mask & (1 << face)) != 0;
        }
    }
    private static volatile boolean boundaryCoverEverUsed;
    public static final ThreadLocal<BoundaryCover> BOUNDARY_COVER = new ThreadLocal<>() {
        @Override public void set(BoundaryCover value) {
            if (value != null) boundaryCoverEverUsed = true;
            super.set(value);
        }
    };
    private static BoundaryCover localBoundaryCover() {
        return boundaryCoverEverUsed ? BOUNDARY_COVER.get() : null;
    }
    /** farfield.boundaryCulling (default on; =false draws every boundary face): use a leaf's baked boundary cover. The thread-local (benches) wins. */
    static boolean boundaryCulling = !"false".equalsIgnoreCase(System.getProperty("farfield.boundaryCulling"));
    private static BoundaryCover cover(VoxelTile tile) {
        var local = localBoundaryCover();
        if (local != null) return local;
        return boundaryCulling && tile.hasBoundaryCover() ? tile::boundaryCovered : null;
    }
    /** Bits of one row (fixed y, z; x along the row) whose boundary face {@code face} is covered. */
    private static long coveredBoundary(BoundaryCover cover, VoxelTile tile, int face, int y, int z, int w, int h, int d) {
        long bits = 0;
        if (cover != null) {
            switch (face) {
                case 0 -> { if (cover.covers(0, 0, y, z)) bits = 1L; }
                case 1 -> { if (cover.covers(1, w - 1, y, z)) bits = 1L << (w - 1); }
                case 2 -> { if (y == 0) for (int x = 0; x < w; x++) if (cover.covers(2, x, y, z)) bits |= 1L << x; }
                case 3 -> { if (y == h - 1) for (int x = 0; x < w; x++) if (cover.covers(3, x, y, z)) bits |= 1L << x; }
                case 4 -> { if (z == 0) for (int x = 0; x < w; x++) if (cover.covers(4, x, y, z)) bits |= 1L << x; }
                default -> { if (z == d - 1) for (int x = 0; x < w; x++) if (cover.covers(5, x, y, z)) bits |= 1L << x; }
            }
        } else {
            switch (face) {
                case 0 -> { if (tile.boundaryCovered(0, 0, y, z)) bits = 1L; }
                case 1 -> { if (tile.boundaryCovered(1, w - 1, y, z)) bits = 1L << (w - 1); }
                case 2 -> { if (y == 0) for (int x = 0; x < w; x++) if (tile.boundaryCovered(2, x, y, z)) bits |= 1L << x; }
                case 3 -> { if (y == h - 1) for (int x = 0; x < w; x++) if (tile.boundaryCovered(3, x, y, z)) bits |= 1L << x; }
                case 4 -> { if (z == 0) for (int x = 0; x < w; x++) if (tile.boundaryCovered(4, x, y, z)) bits |= 1L << x; }
                default -> { if (z == d - 1) for (int x = 0; x < w; x++) if (tile.boundaryCovered(5, x, y, z)) bits |= 1L << x; }
            }
        }
        return bits;
    }

    private static boolean exposedMaterial(VoxelTile tile, VoxelTile detailOwner, int x, int y, int z, int index, int face) {
        var local = localBoundaryCover();
        return exposedMaterial(tile, detailOwner, local, local == null && boundaryCulling && tile.hasBoundaryCover(), x, y, z, index, face);
    }
    private static boolean exposedMaterial(VoxelTile tile, VoxelTile detailOwner, BoundaryCover localCover, boolean useTileCover, int x, int y, int z, int index, int face) {
        int[] step = NEIGHBORS[face];
        int nx = x + step[0], ny = y + step[1], nz = z + step[2];
        if (nx < 0 || nx >= tile.width() || ny < 0 || ny >= tile.height() || nz < 0 || nz >= tile.depth())
            return boundaryExposed(tile, detailOwner, localCover, useTileCover, index, face);
        int other = nx + nz * tile.width() + ny * tile.width() * tile.depth();
        // Sparse details do not prove full coverage of a coarse neighbor face.
        if (detailOwner.isDetailedCell(other)) return true;
        if (solidOccludesFluid(tile, detailOwner, other, face ^ 1)) return false;
        if (tile.colorAt(other) == 0) return true;
        // Cutout voxels cannot prove full occlusion. Equal translucent media
        // suppress their internal boundary; different media retain it.
        if ((tile.occlusionAt(other) & (1 << (face ^ 1))) != 0) return false;
        return tile.layerAt(index) != 2 || tile.layerAt(other) != 2
                || tile.materialIdAt(index) != tile.materialIdAt(other)
                || (tile.materialIdAt(index) == 0 && tile.colorAt(index) != tile.colorAt(other));
    }

    static boolean patchFace(VoxelTile channel,VoxelTile owner,int cell,int face){
        int x=cell%channel.width(),y=cell/(channel.width()*channel.depth()),z=cell/channel.width()%channel.depth();
        return channel.colorAt(cell)!=0&&!owner.isDetailedCell(cell)&&!solidOccludesFluid(channel,owner,cell,face)
                &&exposedMaterial(channel,owner,x,y,z,cell,face);
    }
    /** Unmerged source-cell face for a bounded coarse surface patch. Uses the ordinary mesher's lighting rules. */
    static void writePatchFace(VoxelTile tile,VoxelTile owner,int cell,int face,int material,int[] words,int quad,int[] attributes,float[] positions){
        int x=cell%tile.width(),y=cell/(tile.width()*tile.depth()),z=cell/tile.width()%tile.depth();
        for(int c=0;c<4;c++){
            var corner=FACE_CORNERS[face][c];positions[c*3]=(x+corner[0])*tile.cellSize();
            positions[c*3+1]=(y+corner[1])*tile.cellSize();positions[c*3+2]=(z+corner[2])*tile.cellSize();
        }
        int color=tile.materialIdAt(cell)==0?shade(tile.colorAt(cell),FACE_BRIGHTNESS[face]):tile.tintAt(cell);
        int light=tile.faceLight(cell,face);
        QuadMesh.writeQuad(words,quad,positions,material,light,face,tile.layerAt(cell),color,false);
        int lights=light*0x01010101;
        if(tile.cellSize()>1&&material!=0){
            int axis=face/2,slice=axis==0?x:axis==1?y:z,u=axis==0?y:axis==1?z:x,v=axis==0?z:axis==1?x:y;
            var localCover=localBoundaryCover();
            int sampled=cornerLights(tile,owner,tile.surfaceView(),localCover,localCover==null&&boundaryCulling&&tile.hasBoundaryCover(),face,slice,u,v,1,1);
            if(lightRange(sampled)>1){words[quad*8+6]|=QuadMesh.COARSE_LIGHT_FLAG;lights=sampled;}
        }
        Arrays.fill(attributes,quad*5,quad*5+4,color);attributes[quad*5+4]=lights;
    }

    private static boolean solidOccludesFluid(VoxelTile channel, VoxelTile owner, int index, int face) {
        // Only a fully covered opaque boundary proves that this fluid plane is hidden.
        // Partial solid proxies retain water on their open sides and above their shape.
        return channel != owner && !owner.isDetailedCell(index)
                && owner.colorAt(index) != 0 && (owner.occlusionAt(index) & (1 << face)) != 0;
    }

    /** Integer source rectangles never need a float vertex array or quantization round trip. */
    static void writeRectangle(int[] words,int quad,int x,int y,int z,int sx,int sy,int sz,int scale,
                               int material,int light,int face,int layer,int color){
        if(scale<1)throw new IllegalArgumentException("Invalid rectangle record");
        long x16=((long)x+(face==1?sx:0))*scale*16,y16=((long)y+(face==3?sy:0))*scale*16,z16=((long)z+(face==5?sz:0))*scale*16;
        int axis=face/2,uAxis=(axis+1)%3,vAxis=(axis+2)%3;
        long su16=(long)(uAxis==0?sx:uAxis==1?sy:sz)*scale*16,sv16=(long)(vAxis==0?sx:vAxis==1?sy:sz)*scale*16;
        writeRectangleFixed(words,quad,face,x16,y16,z16,su16,sv16,material,light,layer,color);
    }
    static void writeRectangleFixed(int[] words,int quad,int face,long x16,long y16,long z16,long su16,long sv16,
                                    int material,int light,int layer,int color){
        if(quad<0||(long)quad*8+8>words.length||face<0||face>5||material<0||material>65535
                ||light<0||light>255||layer<0||layer>2)
            throw new IllegalArgumentException("Invalid rectangle record");
        int axis=face/2,uAxis=(axis+1)%3;
        long ex=axis==0?0:uAxis==0?su16:sv16,ey=axis==1?0:uAxis==1?su16:sv16,ez=axis==2?0:uAxis==2?su16:sv16;
        for(int c=0;c<4;c++){
            int[] point=FACE_CORNERS[face][c];
            long px=x16+point[0]*ex,py=y16+point[1]*ey,pz=z16+point[2]*ez;
            if(px<0||px>65535||py<0||py>65535||pz<0||pz>65535)throw new IllegalArgumentException("Rectangle outside normal coordinate range");
            int at=quad*8+c*3/2;
            if((c&1)==0){words[at]=(int)px|((int)py<<16);words[at+1]=(int)pz;}
            else {words[at]|=(int)px<<16;words[at+1]=(int)py|((int)pz<<16);}
        }
        words[quad*8+6]=material|light<<16|face<<24|layer<<27;words[quad*8+7]=color;
    }

    /** Original expanded implementation, retained as an independent geometry reference. */
    public static LodMesh mesh(VoxelTile tile) {
        Objects.requireNonNull(tile, "tile");
        LodMesh solid = meshChannel(tile, tile);
        if (!tile.hasFluid()) return solid;
        LodMesh fluid = meshChannel(tile.fluid(), tile);
        int count = Math.addExact(solid.vertexCount(), fluid.vertexCount());
        if (count > MAX_VERTICES) throw new IllegalArgumentException("Combined solid/fluid geometry exceeds limit");
        float[] positions = Arrays.copyOf(solid.positions(), count * 3);
        int[] colors = Arrays.copyOf(solid.colors(), count);
        System.arraycopy(fluid.positions(), 0, positions, solid.vertexCount() * 3, fluid.vertexCount() * 3);
        System.arraycopy(fluid.colors(), 0, colors, solid.vertexCount(), fluid.vertexCount());
        return new LodMesh(positions, colors, count);
    }

    private static LodMesh meshChannel(VoxelTile tile, VoxelTile detailOwner) {
        int maskSize = Math.max(tile.width() * tile.height(),
                Math.max(tile.width() * tile.depth(), tile.height() * tile.depth()));
        int[] mask = new int[maskSize];
        // Two bounded passes avoid an object for every face and oversize growing buffers.
        long vertexCount = ((long) rectangles(tile, detailOwner, mask, null) + tile.detailMesh().quadCount()) * 6;
        if (vertexCount > MAX_VERTICES) {
            throw new IllegalArgumentException("Tile produces too many mesh vertices: " + vertexCount);
        }
        MeshWriter writer = new MeshWriter((int) vertexCount, tile.cellSize());
        rectangles(tile, detailOwner, mask, writer);
        writer.details(tile.detailMesh());
        return new LodMesh(writer.positions, writer.colors, (int) vertexCount);
    }

    private static int rectangles(VoxelTile tile, VoxelTile detailOwner, int[] mask, MeshWriter writer) {
        int[] dimensions = {tile.width(), tile.height(), tile.depth()};
        int rectangles = 0;
        for (int direction = 0; direction < 6; direction++) {
            int axis = direction / 2;
            int uAxis = (axis + 1) % 3;
            int vAxis = (axis + 2) % 3;
            int width = dimensions[uAxis];
            int height = dimensions[vAxis];
            for (int slice = 0; slice < dimensions[axis]; slice++) {
                for (int v = 0; v < height; v++) {
                    for (int u = 0; u < width; u++) {
                        int x = axis == 0 ? slice : uAxis == 0 ? u : v;
                        int y = axis == 1 ? slice : uAxis == 1 ? u : v;
                        int z = axis == 2 ? slice : uAxis == 2 ? u : v;
                        int color = tile.color(x, y, z);
                        int index = x + z * tile.width() + y * tile.width() * tile.depth();
                        mask[u + v * width] = !detailOwner.isDetailedCell(index) && color != 0
                                && !solidOccludesFluid(tile, detailOwner, index, direction)
                                && exposed(tile, detailOwner, x, y, z, direction) ? color : 0;
                    }
                }
                for (int v = 0; v < height; v++) {
                    for (int u = 0; u < width;) {
                        int color = mask[u + v * width];
                        if (color == 0) {
                            u++;
                            continue;
                        }
                        int cellX = axis == 0 ? slice : uAxis == 0 ? u : v;
                        int cellY = axis == 1 ? slice : uAxis == 1 ? u : v;
                        int cellZ = axis == 2 ? slice : uAxis == 2 ? u : v;
                        int cell = cellX + cellZ * tile.width() + cellY * tile.width() * tile.depth();
                        int spanU = 1;
                        while (u + spanU < width && mask[u + spanU + v * width] == color) {
                            int nx = axis == 0 ? slice : uAxis == 0 ? u + spanU : v;
                            int ny = axis == 1 ? slice : uAxis == 1 ? u + spanU : v;
                            int nz = axis == 2 ? slice : uAxis == 2 ? u + spanU : v;
                            if (!compatibleDrop(tile, direction, cell, nx + nz * tile.width() + ny * tile.width() * tile.depth())) break;
                            spanU++;
                        }
                        int spanV = 1;
                        rows:
                        while (v + spanV < height) {
                            for (int offset = 0; offset < spanU; offset++) {
                                if (mask[u + offset + (v + spanV) * width] != color) {
                                    break rows;
                                }
                                int nx = axis == 0 ? slice : uAxis == 0 ? u + offset : v + spanV;
                                int ny = axis == 1 ? slice : uAxis == 1 ? u + offset : v + spanV;
                                int nz = axis == 2 ? slice : uAxis == 2 ? u + offset : v + spanV;
                                if (!compatibleDrop(tile, direction, cell, nx + nz * tile.width() + ny * tile.width() * tile.depth())) break rows;
                            }
                            spanV++;
                        }
                        if (writer != null) {
                            writer.rectangle(direction, slice, u, v, spanU, spanV, color, tile.topDropAt(cell));
                        }
                        rectangles++;
                        for (int row = 0; row < spanV; row++) {
                            int start = u + (v + row) * width;
                            Arrays.fill(mask, start, start + spanU, 0);
                        }
                        u += spanU;
                    }
                }
            }
        }
        return rectangles;
    }

    private static boolean exposed(VoxelTile tile, VoxelTile detailOwner, int x, int y, int z, int direction) {
        int[] neighbor = NEIGHBORS[direction];
        int nx = x + neighbor[0];
        int ny = y + neighbor[1];
        int nz = z + neighbor[2];
        if (nx < 0 || nx >= tile.width() || ny < 0 || ny >= tile.height() || nz < 0 || nz >= tile.depth())
            return boundaryExposed(tile, detailOwner, x + z * tile.width() + y * tile.width() * tile.depth(), direction);
        int other = nx + nz * tile.width() + ny * tile.width() * tile.depth();
        if (detailOwner.isDetailedCell(other)) return true;
        if (solidOccludesFluid(tile, detailOwner, other, direction ^ 1)) return false;
        if (tile.color(nx, ny, nz) == 0) return true;
        if ((tile.occlusionAt(other) & (1 << (direction ^ 1))) != 0) return false;
        int self = x + z * tile.width() + y * tile.width() * tile.depth();
        return tile.layerAt(self) != 2 || tile.layerAt(other) != 2
                || tile.materialIdAt(self) != tile.materialIdAt(other)
                || (tile.materialIdAt(self) == 0 && tile.colorAt(self) != tile.colorAt(other));
    }

    private static int shade(int color, int brightness) {
        int red = (((color >>> 16) & 255) * brightness + 127) / 255;
        int green = (((color >>> 8) & 255) * brightness + 127) / 255;
        int blue = ((color & 255) * brightness + 127) / 255;
        return (color & 0xff000000) | (red << 16) | (green << 8) | blue;
    }

    private static final class MeshWriter {
        private final float[] positions;
        private final int[] colors;
        private final float cellSize;
        private int vertex;

        private MeshWriter(int vertexCount, int cellSize) {
            positions = new float[vertexCount * 3];
            colors = new int[vertexCount];
            this.cellSize = cellSize;
        }

        private void rectangle(int direction, int slice, int u, int v, int spanU, int spanV, int color, int drop) {
            int axis = direction / 2;
            int uAxis = (axis + 1) % 3;
            float x = (axis == 0 ? slice : uAxis == 0 ? u : v) * cellSize;
            float y = (axis == 1 ? slice : uAxis == 1 ? u : v) * cellSize;
            float z = (axis == 2 ? slice : uAxis == 2 ? u : v) * cellSize;
            float sizeX = (axis == 0 ? 1 : uAxis == 0 ? spanU : spanV) * cellSize;
            float sizeY = (axis == 1 ? 1 : uAxis == 1 ? spanU : spanV) * cellSize;
            float sizeZ = (axis == 2 ? 1 : uAxis == 2 ? spanU : spanV) * cellSize;
            if (drop > 0) {
                if (direction == 3) y -= drop;
                else if (axis != 1) { sizeY -= drop; if (sizeY <= 0) return; }
            }
            int shaded = shade(color, FACE_BRIGHTNESS[direction]);
            for (int triangleCorner : TRIANGLE_CORNERS) {
                int[] corner = FACE_CORNERS[direction][triangleCorner];
                positions[vertex * 3] = x + corner[0] * sizeX;
                positions[vertex * 3 + 1] = y + corner[1] * sizeY;
                positions[vertex * 3 + 2] = z + corner[2] * sizeZ;
                colors[vertex++] = shaded;
            }
        }

        private void details(QuadMesh details) {
            for (int quad = 0; quad < details.quadCount(); quad++) for (int corner : TRIANGLE_CORNERS) {
                for (int axis = 0; axis < 3; axis++) positions[vertex * 3 + axis] = details.position(quad, corner, axis);
                colors[vertex++] = details.cornerColor(quad, corner);
            }
        }
    }
}
