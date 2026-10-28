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

    /** Cancellation is checked between slices, never from an individual surface comparison. */
    public static QuadMesh quads(VoxelTile tile, java.util.function.BooleanSupplier cancelled) {
        Objects.requireNonNull(tile, "tile"); Objects.requireNonNull(cancelled, "cancelled");
        if(Boolean.parseBoolean(System.getProperty("farfield.compactCpuGeometry","true")))return directQuads(tile,cancelled);
        QuadMesh solid = quadsChannel(tile, tile, cancelled);
        QuadMesh combined = tile.hasFluid() ? merge(solid, quadsChannel(tile.fluid(), tile, cancelled)) : solid;
        checkCancelled(cancelled);
        return combined.spatiallyOrderTranslucent();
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
        try{
            scratch.reset(0);
            if(scratch.reusable==null)scratch.reusable=new CompactQuadSource.Builder(palette);else scratch.reusable.reset(palette);
            scratch.direct=scratch.reusable;scratch.remap=remap(tile,palette);
            packedRectangles(tile,tile,scratch,cancelled);appendDetails(scratch.direct,tile.detailMesh(),palette);
            int solid=scratch.direct.count;
            if(tile.hasFluid()){
                var fluid=tile.fluid();scratch.remap=remap(fluid,palette);
                packedRectangles(fluid,tile,scratch,cancelled);appendDetails(scratch.direct,fluid.detailMesh(),palette);
                scratch.direct.fillNormals=solid>0&&scratch.direct.count>solid;
            }
            checkCancelled(cancelled);return scratch.direct.finish().spatiallyOrderTranslucent();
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
        var surfaces=tile.surfaceView();
        boolean bits=tile==owner && tile.width()<=64 && tile.height()<=64 && tile.depth()<=64;
        if(bits)out.buildMasks(tile,cancelled);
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
                    out.mask[u+v*width]=!owner.isDetailedCell(cell)&&tile.colorAt(cell)!=0
                            &&!solidOccludesFluid(tile,owner,cell,face)&&exposedMaterial(tile,owner,x,y,z,cell,face)?cell+1:0;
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
                    while(u+spanU<width && (bits ? (rows[row]&(1L<<(u+spanU)))!=0 && surface==surfaces.key(cell+spanU*du,face)
                            : sameSurfaceKey(surfaces,surface,out.mask[u+spanU+v*width]-1,face)))spanU++;
                    long range=spanU==64?-1L:((1L<<spanU)-1)<<u;
                    int spanV=1;
                    rowsLoop:while(v+spanV<height) {
                        if(bits && (rows[row+spanV]&range)!=range)break;
                        for(int offset=0;offset<spanU;offset++)if(!sameSurfaceKey(surfaces,surface,bits?cell+offset*du+spanV*dv:out.mask[u+offset+(v+spanV)*width]-1,face))break rowsLoop;
                        spanV++;
                    }
                    out.emit(tile,owner,face,slice,u,v,spanU,spanV,cell,surfaces);
                    for(int y=0;y<spanV;y++) {
                        if(bits)rows[row+y]&=~range;
                        else Arrays.fill(out.mask,u+(v+y)*width,u+(v+y)*width+spanU,0);
                    }
                    u+=spanU;
                }
            }
        }
    }

    /** Thread-owned buffers, with a fixed retention ceiling even after a pathological tile. */
    private static final class Scratch {
        int[] words=new int[2048],lights=new int[256],mask=new int[0];
        boolean[] used=new boolean[0]; boolean lit; int count;
        CompactQuadSource.Builder direct,reusable;int[] remap;
        final long[][] faces=new long[6][],occlusion=new long[6][];
        long[] occupied=new long[0];
        void reset(int materials){count=0;lit=false;if(used.length<materials)used=new boolean[materials];else Arrays.fill(used,0,materials,false);}
        void trim(){if(words.length>65536)words=new int[2048];if(lights.length>8192)lights=new int[256];if(mask.length>65536)mask=new int[0];}
        void emit(VoxelTile tile,VoxelTile owner,int face,int slice,int u,int v,int spanU,int spanV,int cell,VoxelTile.SurfaceView surfaces) {
            if(direct!=null){
                int material=tile.materialIdAt(cell),faceLight=surfaces.light(cell,face);
                int meta=remap[material]|faceLight<<16|face<<24|tile.layerAt(cell)<<27,light=0;
                if(tile.cellSize()>1&&material!=0){int sampled=cornerLights(tile,owner,face,slice,u,v,spanU,spanV);if(lightRange(sampled)>1){meta|=QuadMesh.COARSE_LIGHT_FLAG;light=sampled;}}
                int color=material==0?shade(tile.colorAt(cell),FACE_BRIGHTNESS[face]):tile.tintAt(cell);
                direct.rectangle(face,slice,u,v,spanU,spanV,tile.cellSize(),meta,color,light);return;
            }
            if(count>=QuadMesh.MAX_QUADS)throw new IllegalArgumentException("Tile produces too many quads");
            if((count+1)*8>words.length)words=Arrays.copyOf(words,Math.min(QuadMesh.MAX_QUADS*8,Math.max((count+1)*8,words.length*2)));
            int axis=face/2,uAxis=(axis+1)%3;
            int x=axis==0?slice:uAxis==0?u:v,y=axis==1?slice:uAxis==1?u:v,z=axis==2?slice:uAxis==2?u:v;
            int sx=axis==0?1:uAxis==0?spanU:spanV,sy=axis==1?1:uAxis==1?spanU:spanV,sz=axis==2?1:uAxis==2?spanU:spanV;
            int material=tile.materialIdAt(cell);used[material]=true;
            int color=material==0?shade(tile.colorAt(cell),FACE_BRIGHTNESS[face]):tile.tintAt(cell);
            writeRectangle(words,count,x,y,z,sx,sy,sz,tile.cellSize(),material,surfaces.light(cell,face),face,tile.layerAt(cell),color);
            if(tile.cellSize()>1 && material!=0) {
                int light=cornerLights(tile,owner,face,slice,u,v,spanU,spanV);
                if(lightRange(light)>1) {
                    if(count>=lights.length)lights=Arrays.copyOf(lights,Math.max(count+1,lights.length*2));
                    words[count*8+6]|=QuadMesh.COARSE_LIGHT_FLAG;lights[count]=light;lit=true;
                }
            }
            count++;
        }
        void buildMasks(VoxelTile tile,java.util.function.BooleanSupplier cancelled) {
            int w=tile.width(),h=tile.height(),d=tile.depth(),size=h*d;
            if(occupied.length<size)occupied=new long[size];else Arrays.fill(occupied,0,size,0L);
            for(int f=0;f<6;f++) {
                if(occlusion[f]==null||occlusion[f].length<size)occlusion[f]=new long[size];else Arrays.fill(occlusion[f],0,size,0L);
                int planeRows=axisSize(tile,f/2)*axisSize(tile,(f/2+2)%3);
                if(faces[f]==null||faces[f].length<planeRows)faces[f]=new long[planeRows];else Arrays.fill(faces[f],0,planeRows,0L);
            }
            for(int y=0;y<h;y++) {
                checkCancelled(cancelled);
                for(int z=0;z<d;z++)for(int x=0;x<w;x++) {
                    int row=z+y*d,cell=x+row*w;
                    if(tile.colorAt(cell)==0||tile.isDetailedCell(cell))continue;
                    long bit=1L<<x;occupied[row]|=bit;int obstruction=tile.occlusionAt(cell);
                    for(int f=0;f<6;f++)if((obstruction&(1<<f))!=0)occlusion[f][row]|=bit;
                }
            }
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
                long visible=occupied[row]&~hidden;
                while(visible!=0) {
                    int x=Long.numberOfTrailingZeros(visible);visible&=visible-1;
                    int cell=x+row*w;
                    if(tile.layerAt(cell)==2&&!exposedMaterial(tile,tile,x,y,z,cell,f))continue;
                    int slice=f/2==0?x:f/2==1?y:z;
                    int u=f/2==0?y:f/2==1?z:x;
                    int v=f/2==0?z:f/2==1?x:y;
                    faces[f][slice*axisSize(tile,(f/2+2)%3)+v]|=1L<<u;
                }
            }
        }
    }

    /** Average exposed surface cells around each vertex; keep the uniform fast path for tiny differences. */
    private static int cornerLights(VoxelTile tile,VoxelTile owner,int face,int slice,int u,int v,int spanU,int spanV) {
        int axis=face/2,uAxis=(axis+1)%3,vAxis=(axis+2)%3;
        int packed=0;
        for(int corner=0;corner<4;corner++) {
            int[] point=FACE_CORNERS[face][corner];
            int vertexU=u+(point[uAxis]==0?0:spanU),vertexV=v+(point[vAxis]==0?0:spanV);
            int block=0,sky=0,samples=0;
            for(int dv=-1;dv<=0;dv++)for(int du=-1;du<=0;du++) {
                int su=vertexU+du,sv=vertexV+dv;
                if(su<0||su>=axisSize(tile,uAxis)||sv<0||sv>=axisSize(tile,vAxis))continue;
                int x=axis==0?slice:uAxis==0?su:sv;
                int y=axis==1?slice:uAxis==1?su:sv;
                int z=axis==2?slice:uAxis==2?su:sv;
                int index=x+z*tile.width()+y*tile.width()*tile.depth();
                if(tile.colorAt(index)==0||owner.isDetailedCell(index)||!exposedMaterial(tile,owner,x,y,z,index,face))continue;
                int light=tile.faceLight(index,face);block+=light&15;sky+=(light>>>4)&15;samples++;
            }
            if(samples==0) {
                int centerU=Math.clamp(vertexU==u+spanU?vertexU-1:vertexU,0,axisSize(tile,uAxis)-1);
                int centerV=Math.clamp(vertexV==v+spanV?vertexV-1:vertexV,0,axisSize(tile,vAxis)-1);
                int x=axis==0?slice:uAxis==0?centerU:centerV;
                int y=axis==1?slice:uAxis==1?centerU:centerV;
                int z=axis==2?slice:uAxis==2?centerU:centerV;
                int fallback=tile.faceLight(x+z*tile.width()+y*tile.width()*tile.depth(),face);block=fallback&15;sky=(fallback>>>4)&15;samples=1;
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

    /**
     * farfield.fluidSeams: a fluid body continues across the sides and the floor of its tile, so those translucent
     * faces would stack inside it; its top edge is a surface unless the bake marked the same fluid above.
     * Default on: under classic transparency the stacked walls show as a dark grid at grazing angles.
     */
    private static final boolean FLUID_SEAMS = Boolean.parseBoolean(System.getProperty("farfield.fluidSeams","true"));
    private static boolean boundaryExposed(VoxelTile tile, VoxelTile detailOwner, int index, int face) {
        return tile == detailOwner || !FLUID_SEAMS || face == 3 && (tile.occlusionAt(index) & 8) == 0;
    }

    private static boolean exposedMaterial(VoxelTile tile, VoxelTile detailOwner, int x, int y, int z, int index, int face) {
        int[] step = NEIGHBORS[face];
        int nx = x + step[0], ny = y + step[1], nz = z + step[2];
        if (nx < 0 || nx >= tile.width() || ny < 0 || ny >= tile.height() || nz < 0 || nz >= tile.depth())
            return boundaryExposed(tile, detailOwner, index, face);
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
            int sampled=cornerLights(tile,owner,face,slice,u,v,1,1);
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
        if(quad<0||(long)quad*8+8>words.length||face<0||face>5||material<0||material>65535
                ||light<0||light>255||layer<0||layer>2||scale<1)
            throw new IllegalArgumentException("Invalid rectangle record");
        for(int c=0;c<4;c++){
            int[] point=FACE_CORNERS[face][c];
            long px=((long)x+point[0]*(long)sx)*scale*16,py=((long)y+point[1]*(long)sy)*scale*16,pz=((long)z+point[2]*(long)sz)*scale*16;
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
                        int spanU = 1;
                        while (u + spanU < width && mask[u + spanU + v * width] == color) {
                            spanU++;
                        }
                        int spanV = 1;
                        rows:
                        while (v + spanV < height) {
                            for (int offset = 0; offset < spanU; offset++) {
                                if (mask[u + offset + (v + spanV) * width] != color) {
                                    break rows;
                                }
                            }
                            spanV++;
                        }
                        if (writer != null) {
                            writer.rectangle(direction, slice, u, v, spanU, spanV, color);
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

        private void rectangle(int direction, int slice, int u, int v, int spanU, int spanV, int color) {
            int axis = direction / 2;
            int uAxis = (axis + 1) % 3;
            float x = (axis == 0 ? slice : uAxis == 0 ? u : v) * cellSize;
            float y = (axis == 1 ? slice : uAxis == 1 ? u : v) * cellSize;
            float z = (axis == 2 ? slice : uAxis == 2 ? u : v) * cellSize;
            float sizeX = (axis == 0 ? 1 : uAxis == 0 ? spanU : spanV) * cellSize;
            float sizeY = (axis == 1 ? 1 : uAxis == 1 ? spanU : spanV) * cellSize;
            float sizeZ = (axis == 2 ? 1 : uAxis == 2 ? spanU : spanV) * cellSize;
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
