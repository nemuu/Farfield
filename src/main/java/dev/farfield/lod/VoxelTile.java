package dev.farfield.lod;

import java.util.Objects;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;

/** An immutable chunk-local grid. Zero is empty; every other color is occupied ARGB. */
public final class VoxelTile {
    public static final int MAX_DIMENSION = 4096;
    public static final int MAX_CELLS = 1_048_576;
    public static final int MAX_CELL_SIZE = 1_048_576;
    public static final int MAX_MATERIALS = 65_536;
    public static final int MAX_MATERIAL_KEY_BYTES = 4096;
    public static final int MAX_PALETTE_BYTES = 4 * 1024 * 1024;
    public static final int MAX_DETAIL_QUADS = 262_144; // Bounded geometry plus 20-byte corner attributes per quad.
    public static final int MAX_COARSE_DETAIL_QUADS = 65_536;

    private final int chunkX;
    private final int chunkZ;
    private final int minY;
    private final int width;
    private final int height;
    private final int depth;
    private final int cellSize;
    private final PackedVoxelCells cells;
    private final String[] materialKeys;
    private final long[] faceLights;
    private final int[] detailCells;
    private final java.util.BitSet detailed;
    private final QuadMesh detailMesh;
    private final VoxelTile fluid;
    /** Accumulated reduction loss in block units, per octant; -1 is legacy/unknown. */
    private final float[] lodErrors;
    private final boolean knownEmpty;
    /**
     * Optional per-cell top surface drop in blocks (0..cellSize-1, unsigned byte) for coarse fluid channels.
     * Lets coarse water bodies keep their exact block-level top Y instead of stepping up to the coarse grid ceiling.
     */
    private final byte[] topDrops;
    /**
     * Optional, 16³ unit-cell leaves only: for each face (WEST..SOUTH) and each of its 256 boundary cells, whether the
     * block across the tile boundary fully covers that face (bit {@link #boundaryIndex}). Computed by the bake from its
     * neighbour window, so it changes exactly when the leaf is rebaked. Null: every boundary face is exposed.
     */
    private final long[] boundaryCover;
    // Presence still selects directional reduction. The private negative tuple means six copies of scalar light.
    private static final long[] SCALAR_FACES={-1L};
    private static final long[] UNIFORM_SCALAR_FACES={-2L};
    private static final PackedVoxelCells EMPTY_CELLS_4096=new PackedVoxelCells(4096),EMPTY_CELLS_512=new PackedVoxelCells(512);
    private static final float[] EMPTY_ERRORS=new float[8];
    /** A certificate, never inferred from a zero-face mesh. Shared channels are private and immutable. */
    public static VoxelTile emptyBrick(int chunkX,int chunkZ,int minY,int cellSize){
        return new VoxelTile(chunkX,chunkZ,minY,16,16,16,cellSize);
    }
    private VoxelTile(int chunkX,int chunkZ,int minY,int width,int height,int depth,int cellSize){
        int count=checkedCellCount(width,height,depth,cellSize);
        this.chunkX=chunkX;this.chunkZ=chunkZ;this.minY=minY;this.width=width;this.height=height;this.depth=depth;this.cellSize=cellSize;
        cells=count==4096?EMPTY_CELLS_4096:count==512?EMPTY_CELLS_512:new PackedVoxelCells(count);
        materialKeys=new String[]{""};detailCells=new int[0];detailed=new java.util.BitSet();detailMesh=QuadMesh.empty();
        fluid=null;faceLights=null;lodErrors=EMPTY_ERRORS;knownEmpty=true;boundaryCover=null;topDrops=null;
    }
    private static boolean zeroErrors(float[] values){for(float value:values)if(value!=0)return false;return true;}
    public boolean isKnownEmpty(){return knownEmpty;}

    public VoxelTile(int chunkX, int chunkZ, int minY, int width, int height,
                     int depth, int cellSize, int[] colors) {
        this(chunkX, chunkZ, minY, width, height, depth, cellSize, colors,
                new String[]{""}, null, null, null, null, new int[0], QuadMesh.empty(), null, true);
    }

    /** Material zero is a color-only proxy; color zero alone denotes air. */
    public VoxelTile(int chunkX, int chunkZ, int minY, int width, int height,
                     int depth, int cellSize, int[] colors, String[] materialKeys,
                     int[] materialIds, int[] tints, byte[] lights, byte[] layers) {
        this(chunkX, chunkZ, minY, width, height, depth, cellSize, colors,
                materialKeys, materialIds, tints, lights, layers, new int[0], QuadMesh.empty(), null, false);
    }

    /** Listed cells are completely replaced by a bounded surface mesh, including cells with no visible quads. */
    public VoxelTile(int chunkX, int chunkZ, int minY, int width, int height,
                     int depth, int cellSize, int[] colors, String[] materialKeys,
                     int[] materialIds, int[] tints, byte[] lights, byte[] layers,
                     int[] detailCells, QuadMesh detailMesh) {
        this(chunkX, chunkZ, minY, width, height, depth, cellSize, colors,
                materialKeys, materialIds, tints, lights, layers, detailCells, detailMesh, null, false);
    }

    /** Six boundary-face coverage bits, in WEST/EAST/DOWN/UP/NORTH/SOUTH order. */
    public VoxelTile(int chunkX, int chunkZ, int minY, int width, int height,
                     int depth, int cellSize, int[] colors, String[] materialKeys,
                     int[] materialIds, int[] tints, byte[] lights, byte[] layers,
                     int[] detailCells, QuadMesh detailMesh, byte[] occlusionMasks) {
        this(chunkX, chunkZ, minY, width, height, depth, cellSize, colors,
                materialKeys, materialIds, tints, lights, layers, detailCells, detailMesh, occlusionMasks, false);
    }

    private VoxelTile(int chunkX, int chunkZ, int minY, int width, int height,
                      int depth, int cellSize, int[] colors, String[] materialKeys,
                      int[] materialIds, int[] tints, byte[] lights, byte[] layers,
                      int[] detailCells, QuadMesh detailMesh, byte[] occlusionMasks, boolean colorOnly) {
        this(chunkX,chunkZ,minY,width,height,depth,cellSize,
                PackedVoxelCells.copy(checkedCellCount(width,height,depth,cellSize),materialKeys,colors,materialIds,tints,lights,layers,occlusionMasks,colorOnly),
                checkedMaterialKeys(materialKeys),detailCells,detailMesh,null);
    }
    private VoxelTile(int chunkX,int chunkZ,int minY,int width,int height,int depth,int cellSize,
                      PackedVoxelCells cells,String[] materialKeys,int[] detailCells,QuadMesh detailMesh,long[] faceLights){
        int count=checkedCellCount(width,height,depth,cellSize);
        if(cells.size()!=count)throw new IllegalArgumentException("Cell count does not match dimensions");
        Objects.requireNonNull(detailCells, "detailCells");
        this.detailMesh = Objects.requireNonNull(detailMesh, "detailMesh");
        if (detailCells.length > count || detailMesh.quadCount() > MAX_DETAIL_QUADS
                || (detailCells.length == 0 && detailMesh.quadCount() != 0)
                || (cellSize>1&&detailMesh.quadCount()>MAX_COARSE_DETAIL_QUADS)) {
            throw new IllegalArgumentException("Surface patches exceed replacement-cell or geometry bounds");
        }
        this.detailCells = detailCells.clone();
        this.detailed = new java.util.BitSet();
        int previous = -1;
        for (int index : this.detailCells) {
            if (index <= previous || index >= count) throw new IllegalArgumentException("Detail cells must be sorted, unique and inside the tile");
            detailed.set(index);
            previous = index;
        }
        for (int quad = 0; quad < detailMesh.quadCount(); quad++) {
            if (cellSize==1&&!detailMesh.isDetail(quad)) throw new IllegalArgumentException("Native detail mesh contains a coarse record");
        }
        if (detailMesh.quadCount() != 0) {
            var bounds = detailMesh.bounds();
            if (bounds.minX() < -1.5f || bounds.minY() < -1.5f || bounds.minZ() < -1.5f
                    || bounds.maxX() > (double) width * cellSize + 1.5
                    || bounds.maxY() > (double) height * cellSize + 1.5
                    || bounds.maxZ() > (double) depth * cellSize + 1.5) {
                throw new IllegalArgumentException("Detail geometry extends outside the tile's model-overhang allowance");
            }
        }
        this.chunkX=chunkX;this.chunkZ=chunkZ;this.minY=minY;this.width=width;this.height=height;this.depth=depth;this.cellSize=cellSize;
        this.cells=cells;this.materialKeys=materialKeys;this.faceLights=faceLights;
        this.fluid=null;this.knownEmpty=false;this.lodErrors=new float[8];this.boundaryCover=null;this.topDrops=null;
    }

    /** Decoder-only handoff of checked cells/palette/faces/errors. Detail indexes keep the original defensive copy. */
    static VoxelTile takeDecodedOwnership(int x,int z,int minY,int width,int height,int depth,int cellSize,
                                         PackedVoxelCells cells,String[] keys,int[] details,QuadMesh mesh,long[] faces,float[] errors){
        if(faces!=null&&faces.length!=cells.size())throw new IllegalArgumentException("Face light channel must match cell count");
        if(errors.length!=8)throw new IllegalArgumentException("Eight octant errors required");
        for(float error:errors)if(!dev.farfield.lod.selection.ContentLod.validError(error))throw new IllegalArgumentException("Invalid reduction error");
        var tile=new VoxelTile(x,z,minY,width,height,depth,cellSize,cells,keys,details,mesh,compactFaceLights(cells,faces));
        return new VoxelTile(tile,null,tile.faceLights,errors);
    }
    private static long[] compactFaceLights(PackedVoxelCells cells,long[] faces){
        if(faces==null||faces.length==1)return faces;
        int last=faces.length-1;long first=faces[0],end=faces[last];
        boolean constant=end==first,scalar=end==cells.light(last)*0x010101010101L;
        if(!constant&&!scalar)return faces;
        for(int i=0;i<faces.length;i++){
            long value=faces[i];constant&=value==first;scalar&=value==cells.light(i)*0x010101010101L;
            if(!constant&&!scalar)return faces;
        }
        return scalar?(constant?UNIFORM_SCALAR_FACES:SCALAR_FACES):new long[]{first};
    }

    /**
     * Single-owner capture buffer. build transfers the buffers and seals this builder;
     * every subsequent write fails, so a frozen tile never needs channel-sized clones.
     */
    public static final class Builder {
        private final PackedVoxelCells cells;
        private final long[] faces;
        private boolean sealed;
        private int maxMaterial;
        public Builder(int count){
            if(count<1||count>MAX_CELLS)throw new IllegalArgumentException("Invalid capture cell count");
            cells=new PackedVoxelCells(count);faces=new long[count];
        }
        private void writable(){if(sealed)throw new IllegalStateException("Capture builder is sealed");}
        public void set(int index,int color,int material,int tint,int light,int layer,int occlusion){
            writable();cells.set(index,color,material,tint,light,layer,occlusion);
            maxMaterial=Math.max(maxMaterial,material);faces[index]=(light&255L)*0x010101010101L;
        }
        /** A cell packed as {@code set} packs it, with its face lights (low 48 bits): the bake kernel's output. */
        public void setPacked(int index,long appearance,int metadata,long faces){
            writable();int material=metadata&65535,layer=(metadata>>>24)&3;
            if(layer>2||(faces>>>48)!=0)throw new IllegalArgumentException("Invalid packed voxel cell");
            cells.setPacked(index,appearance,metadata);maxMaterial=Math.max(maxMaterial,material);this.faces[index]=faces;
        }
        public void faceLights(int index,long value){
            writable();if((value>>>48)!=0)throw new IllegalArgumentException("Invalid face light bits");faces[index]=value;
        }
        public void continues(int index,int face){
            writable();if(face<0||face>=6)throw new IllegalArgumentException("Invalid face");
            cells.metadata[index]|=1<<(26+face);
        }
        public VoxelTile build(int x,int z,int minY,int width,int height,int depth,int cellSize,String[] keys,int[] detailCells,QuadMesh details){
            writable();var palette=checkedMaterialKeys(keys);
            if(maxMaterial>=palette.length)throw new IllegalArgumentException("Capture material exceeds palette");
            var result=new VoxelTile(x,z,minY,width,height,depth,cellSize,cells,palette,detailCells,details,faces);
            sealed=true;return result;
        }
    }

    private VoxelTile(VoxelTile solid, VoxelTile fluid) {
        this(solid, fluid, solid.faceLights);
    }
    private VoxelTile(VoxelTile solid, VoxelTile fluid, long[] faceLights) {
        this(solid,fluid,faceLights,solid.lodErrors);
    }
    private VoxelTile(VoxelTile solid, VoxelTile fluid, long[] faceLights,float[] lodErrors) {
        this(solid,fluid,faceLights,lodErrors,solid.boundaryCover);
    }
    private VoxelTile(VoxelTile solid, VoxelTile fluid, long[] faceLights,float[] lodErrors,long[] boundaryCover) {
        this(solid, fluid, faceLights, lodErrors, boundaryCover, solid.topDrops);
    }
    private VoxelTile(VoxelTile solid, VoxelTile fluid, long[] faceLights,float[] lodErrors,long[] boundaryCover,byte[] topDrops) {
        if (fluid != null && (fluid.fluid != null || fluid.hasDetails()
                || fluid.chunkX != solid.chunkX || fluid.chunkZ != solid.chunkZ || fluid.minY != solid.minY
                || fluid.width != solid.width || fluid.height != solid.height || fluid.depth != solid.depth
                || fluid.cellSize != solid.cellSize)) {
            throw new IllegalArgumentException("Fluid must be a matching, single-channel grid without detail patches");
        }
        this.chunkX = solid.chunkX; this.chunkZ = solid.chunkZ; this.minY = solid.minY;
        this.width = solid.width; this.height = solid.height; this.depth = solid.depth; this.cellSize = solid.cellSize;
        this.cells=solid.cells;this.materialKeys=solid.materialKeys;
        this.faceLights = faceLights;
        this.detailCells = solid.detailCells; this.detailed = solid.detailed; this.detailMesh = solid.detailMesh;
        this.fluid = fluid;
        this.lodErrors=lodErrors;
        this.knownEmpty=solid.knownEmpty&&fluid==null&&zeroErrors(lodErrors);
        this.boundaryCover=boundaryCover;
        this.topDrops=topDrops;
    }
    public VoxelTile withTopDrops(byte[] drops){
        if(drops==null)return topDrops==null?this:new VoxelTile(this,fluid,faceLights,lodErrors,boundaryCover,null);
        if(drops.length!=cells.size())throw new IllegalArgumentException("Top drops must match cell count");
        return new VoxelTile(this,fluid,faceLights,lodErrors,boundaryCover,drops.clone());
    }
    public boolean hasTopDrops(){return topDrops!=null;}
    public byte[] topDrops(){return topDrops==null?null:topDrops.clone();}
    byte[] topDropsRaw(){return topDrops;}
    int topDropAt(int index){return topDrops==null?0:Byte.toUnsignedInt(topDrops[index]);}
    public static final int BOUNDARY_COVER_WORDS=24;
    /** Bit of a boundary cell inside its face's 256-bit plane: x faces by (y,z), y faces by (z,x), z faces by (y,x). */
    public static int boundaryIndex(int face,int x,int y,int z){
        int plane=face<2?y*16+z:face<4?z*16+x:y*16+x;return face*256+plane;
    }
    /** This leaf with its boundary cover (24 words), or without one when null. */
    public VoxelTile withBoundaryCover(long[] words){
        if(words==null)return boundaryCover==null?this:new VoxelTile(this,fluid,faceLights,lodErrors,null);
        if(words.length!=BOUNDARY_COVER_WORDS||width!=16||height!=16||depth!=16||cellSize!=1)
            throw new IllegalArgumentException("Boundary cover needs a 16³ unit-cell leaf and 24 words");
        return new VoxelTile(this,fluid,faceLights,lodErrors,words.clone());
    }
    public boolean hasBoundaryCover(){return boundaryCover!=null;}
    public long[] boundaryCoverWords(){return boundaryCover==null?null:boundaryCover.clone();}
    /** Whether the boundary face {@code face} of cell (x,y,z) is covered by the neighbouring block; false without a cover. */
    public boolean boundaryCovered(int face,int x,int y,int z){
        if(boundaryCover==null)return false;int bit=boundaryIndex(face,x,y,z);
        return (boundaryCover[bit>>>6]&(1L<<bit))!=0;
    }

    public float[] lodErrors(){return lodErrors.clone();}
    public float channelLodError(){
        float error=0;for(float value:lodErrors){if(value<0)return -1;error=Math.max(error,value);}
        return error;
    }
    public float lodError(){
        float error=channelLodError();if(error<0)return -1;
        if(fluid!=null){float value=fluid.lodError();if(value<0)return -1;error=Math.max(error,value);}
        return error;
    }
    public VoxelTile withLodErrors(float[] errors){
        if(errors.length!=8)throw new IllegalArgumentException("Eight octant errors required");
        for(float error:errors)if(!dev.farfield.lod.selection.ContentLod.validError(error))throw new IllegalArgumentException("Invalid reduction error");
        return new VoxelTile(this,fluid,faceLights,errors.clone());
    }

    /** Adds an independent immutable fluid channel; null removes it. Existing accessors address solid data. */
    public VoxelTile withFluid(VoxelTile fluid) {
        return this.fluid == fluid ? this : new VoxelTile(this, fluid);
    }
    /** Nullable; an absent channel contains no known fluid. */
    public VoxelTile fluid() { return fluid; }
    public boolean hasFluid() { return fluid != null; }

    /** Optional six directional light bytes, WEST/EAST/DOWN/UP/NORTH/SOUTH. */
    public VoxelTile withFaceLights(long[] values) {
        if (values == null) return faceLights == null ? this : new VoxelTile(this, fluid, null);
        if (values.length != cells.size()) throw new IllegalArgumentException("Face light channel must match cell count");
        for (long value : values) if ((value >>> 48) != 0) throw new IllegalArgumentException("Invalid face light bits");
        return new VoxelTile(this, fluid, compactFaceLights(cells,values.clone()));
    }
    public boolean hasFaceLights() { return faceLights != null; }
    public long[] faceLights() {
        if(faceLights==null)return null;
        if(faceLights.length!=1)return faceLights.clone();
        var result=new long[cells.size()];long value=faceLights[0];
        if(value<0)for(int i=0;i<result.length;i++)result[i]=lightAt(i)*0x010101010101L;
        else java.util.Arrays.fill(result,value);
        return result;
    }
    public long packedFaceLights(int index) {
        long[] values=faceLights;
        if(values!=null&&values.length>1)return values[index];
        return compactFaceLight(index,values);
    }
    private long compactFaceLight(int index,long[] values){
        if(values==null||values[0]<0)return lightAt(index)*0x010101010101L;
        Objects.checkIndex(index,cells.size());return values[0];
    }
    public int faceLight(int index, int face) {
        if (face < 0 || face >= 6) throw new IllegalArgumentException("Invalid face");
        return (int) (packedFaceLights(index) >>> (face * 8)) & 255;
    }

    /**
     * Vertical cell slice, preserving both channels. Outside this known column's vertical
     * extent is padded with air. Never use this operation to stand in for an unknown chunk.
     * Detail coordinates stay block-local and are rebased without losing their 1/512 precision.
     */
    public VoxelTile sliceY(int firstCellY, int cellCount) {
        int count = checkedCellCount(width, cellCount, depth, cellSize);
        int nextMinY = Math.toIntExact((long) minY + (long) firstCellY * cellSize);
        if(firstCellY==0&&cellCount==height)return this;
        var nextCells=new PackedVoxelCells(count);
        boolean inside=firstCellY>=0&&(long)firstCellY+cellCount<=height;
        boolean scalarFaces=faceLights==SCALAR_FACES||faceLights==UNIFORM_SCALAR_FACES;
        boolean shareFaces=faceLights!=null&&faceLights.length==1&&(scalarFaces||faceLights[0]==0||inside);
        long[] nextFaces=faceLights==null?null:shareFaces?faceLights:new long[count];
        if(faceLights==UNIFORM_SCALAR_FACES&&!inside&&lightAt(0)!=0)nextFaces=SCALAR_FACES;
        byte[] nextDrops=topDrops==null?null:new byte[count];
        boolean anyDrop=false;
        int plane = width * depth;
        for (int y = 0; y < cellCount; y++) {
            long sourceY = (long) firstCellY + y;
            if (sourceY < 0 || sourceY >= height) continue;
            int source = (int) sourceY * plane, target = y * plane;
            System.arraycopy(cells.appearance,source,nextCells.appearance,target,plane);
            System.arraycopy(cells.metadata,source,nextCells.metadata,target,plane);
            if(nextDrops!=null){
                System.arraycopy(topDrops,source,nextDrops,target,plane);
                for(int k=0;k<plane;k++)if(nextDrops[target+k]!=0){anyDrop=true;break;}
            }
            if(nextFaces!=null&&!shareFaces){
                if(faceLights.length==1)java.util.Arrays.fill(nextFaces,target,target+plane,faceLights[0]);
                else System.arraycopy(faceLights,source,nextFaces,target,plane);
            }
        }
        int[] nextDetails = java.util.Arrays.stream(detailCells)
                .filter(index -> index / plane >= firstCellY && (long) index / plane < (long) firstCellY + cellCount)
                .map(index -> index - firstCellY * plane).toArray();
        int[] selected = new int[detailMesh.quadCount()];
        int selectedCount = 0;
        float offset = (float) ((long) firstCellY * cellSize);
        for (int quad = 0; quad < detailMesh.quadCount(); quad++) {
            // Face centers on a cell boundary belong below for UP, above for DOWN.
            // Native horizontal side faces have their centers strictly inside their block.
            double center = 0;
            for (int corner = 0; corner < 4; corner++) center += detailMesh.position(quad, corner, 1) / 4.0;
            if (detailMesh.face(quad) == 3) center -= 1.0 / 1024;
            int ownerY = detailOwnerY(quad, center);
            if (ownerY >= firstCellY && (long) ownerY < (long) firstCellY + cellCount) selected[selectedCount++] = quad;
        }
        int[] words = new int[selectedCount * QuadMesh.WORDS_PER_QUAD];
        int[] attributes = new int[selectedCount * QuadMesh.CORNER_WORDS];
        var usedKeys = new java.util.TreeSet<String>();
        usedKeys.add("");
        String[] sourceKeys = detailMesh.materialKeys();
        for (int out = 0; out < selectedCount; out++) usedKeys.add(sourceKeys[detailMesh.materialId(selected[out])]);
        String[] selectedKeys = usedKeys.toArray(String[]::new);
        var remap = new java.util.HashMap<String, Integer>();
        for (int i = 0; i < selectedKeys.length; i++) remap.put(selectedKeys[i], i);
        float[] positions = new float[12];
        for (int out = 0; out < selectedCount; out++) {
            int quad = selected[out];
            for (int corner = 0; corner < 4; corner++) for (int axis = 0; axis < 3; axis++)
                positions[corner * 3 + axis] = detailMesh.position(quad, corner, axis) - (axis == 1 ? offset : 0);
            QuadMesh.writeQuad(words, out, positions, remap.get(sourceKeys[detailMesh.materialId(quad)]), detailMesh.light(quad),
                    detailMesh.face(quad), detailMesh.layer(quad), detailMesh.color(quad), detailMesh.isDetail(quad));
            words[out*8+6]|=detailMesh.wordAt(quad*8+6)&QuadMesh.COARSE_LIGHT_FLAG;
            detailMesh.copyCornerAttributes(quad, attributes, out);
        }
        QuadMesh nextMesh = selectedCount == 0 ? QuadMesh.empty() : new QuadMesh(words, selectedCount, selectedKeys, attributes);
        VoxelTile result=new VoxelTile(chunkX,chunkZ,nextMinY,width,cellCount,depth,cellSize,nextCells,materialKeys,nextDetails,nextMesh,compactFaceLights(nextCells,nextFaces));
        if(anyDrop)result=result.withTopDrops(nextDrops);
        float[] sliceErrors=new float[8];java.util.Arrays.fill(sliceErrors,channelLodError());result=result.withLodErrors(sliceErrors);
        return fluid == null ? result : result.withFluid(fluid.sliceY(firstCellY, cellCount));
    }

    private int detailOwnerY(int quad, double centerY) {
        return detailOwnerCell(quad)/(width*depth);
    }
    int detailOwnerCell(int quad) {
        double centerY=0;for(int corner=0;corner<4;corner++)centerY+=detailMesh.position(quad,corner,1)/4.0;
        double centerX = 0, centerZ = 0;
        for (int corner = 0; corner < 4; corner++) {
            centerX += detailMesh.position(quad, corner, 0) / 4.0;
            centerZ += detailMesh.position(quad, corner, 2) / 4.0;
        }
        // A boundary face belongs to the voxel behind its outward normal. Without
        // this offset, upper faces move into the next section when both cells are detailed.
        int face = detailMesh.face(quad);
        if (face / 2 == 0) centerX -= (face % 2 == 0 ? -1 : 1) * 0.0001;
        if (face / 2 == 1) centerY -= (face % 2 == 0 ? -1 : 1) * 0.0001;
        if (face / 2 == 2) centerZ -= (face % 2 == 0 ? -1 : 1) * 0.0001;
        int cx = Math.clamp((int) Math.floor(centerX / cellSize), 0, width - 1);
        int cy = Math.clamp((int) Math.floor(centerY / cellSize), 0, height - 1);
        int cz = Math.clamp((int) Math.floor(centerZ / cellSize), 0, depth - 1);
        if (detailed.get(cx + cz * width + cy * width * depth)) return cx+cz*width+cy*width*depth;
        // Overhanging models may have centers just outside their replacement cell.
        // Assign the complete quad once to a nearby detailed owner, never split its UVs.
        double best = Double.POSITIVE_INFINITY;
        int ownerCell = -1;
        for (int y = Math.max(0, cy - 3); y <= Math.min(height - 1, cy + 3); y++)
            for (int z = Math.max(0, cz - 3); z <= Math.min(depth - 1, cz + 3); z++)
                for (int x = Math.max(0, cx - 3); x <= Math.min(width - 1, cx + 3); x++) {
                    if (!detailed.get(x + z * width + y * width * depth)) continue;
                    double dx = (x + .5) * cellSize - centerX, dy = (y + .5) * cellSize - centerY;
                    double dz = (z + .5) * cellSize - centerZ, distance = dx * dx + dy * dy + dz * dz;
                    if (distance < best) { best = distance; ownerCell = x+z*width+y*width*depth; }
                }
        if (ownerCell < 0) throw new IllegalArgumentException("Detail quad has no nearby replacement cell owner");
        return ownerCell;
    }

    static String[] checkedMaterialKeys(String[] keys) {
        Objects.requireNonNull(keys, "materialKeys");
        if (keys.length < 1 || keys.length > MAX_MATERIALS || !"".equals(keys[0])) {
            throw new IllegalArgumentException("Material palette requires color-only slot zero and at most " + MAX_MATERIALS + " entries");
        }
        String[] copy = keys.clone();
        var unique = new HashSet<String>();
        long bytes = 0;
        for (int i = 0; i < copy.length; i++) {
            String key = Objects.requireNonNull(copy[i], "material key");
            if (key.length() > MAX_MATERIAL_KEY_BYTES || !StandardCharsets.UTF_8.newEncoder().canEncode(key)) {
                throw new IllegalArgumentException("Invalid or excessive material key text");
            }
            int size = key.getBytes(StandardCharsets.UTF_8).length;
            bytes += size;
            if ((i > 0 && key.isBlank()) || size > MAX_MATERIAL_KEY_BYTES || bytes > MAX_PALETTE_BYTES || !unique.add(key)) {
                throw new IllegalArgumentException("Invalid, duplicate or excessive material palette entry");
            }
        }
        return copy;
    }

    static int checkedCellCount(int width, int height, int depth, int cellSize) {
        if (width < 1 || width > MAX_DIMENSION || height < 1 || height > MAX_DIMENSION
                || depth < 1 || depth > MAX_DIMENSION) {
            throw new IllegalArgumentException("Tile dimensions must be between 1 and " + MAX_DIMENSION);
        }
        if (cellSize < 1 || cellSize > MAX_CELL_SIZE) {
            throw new IllegalArgumentException("Invalid tile cell size: " + cellSize);
        }
        long count = (long) width * height * depth;
        if (count > MAX_CELLS) {
            throw new IllegalArgumentException("Tile exceeds " + MAX_CELLS + " cells");
        }
        return (int) count;
    }

    public int chunkX() { return chunkX; }
    public int chunkZ() { return chunkZ; }
    public int minY() { return minY; }
    public int width() { return width; }
    public int height() { return height; }
    public int depth() { return depth; }
    public int cellSize() { return cellSize; }

    public int[] colors() { var out=new int[cells.size()];for(int i=0;i<out.length;i++)out[i]=colorAt(i);return out; }
    public String[] materialKeys() { return materialKeys.clone(); }
    public int[] materialIds() { var out=new int[cells.size()];for(int i=0;i<out.length;i++)out[i]=materialIdAt(i);return out; }
    public int[] tints() { var out=new int[cells.size()];for(int i=0;i<out.length;i++)out[i]=tintAt(i);return out; }
    public byte[] lights() { var out=new byte[cells.size()];for(int i=0;i<out.length;i++)out[i]=(byte)lightAt(i);return out; }
    public byte[] layers() { var out=new byte[cells.size()];for(int i=0;i<out.length;i++)out[i]=(byte)layerAt(i);return out; }
    public byte[] occlusionMasks() { var out=new byte[cells.size()];for(int i=0;i<out.length;i++)out[i]=(byte)occlusionAt(i);return out; }
    public int occlusionMask(int x, int y, int z) { return occlusionAt(index(x, y, z)); }
    public int[] detailCells() { return detailCells.clone(); }
    public QuadMesh detailMesh() { return detailMesh; }
    public VoxelTile withSurfacePatches(int[] cells,QuadMesh mesh){
        var result=new VoxelTile(chunkX,chunkZ,minY,width,height,depth,cellSize,this.cells,materialKeys,cells,mesh,compactFaceLights(this.cells,faceLights)).withLodErrors(lodErrors);
        return fluid==null?result:result.withFluid(fluid);
    }
    public boolean hasDetails() { return detailCells.length != 0; }
    public boolean isDetailedCell(int index) {
        if (index < 0 || index >= cells.size()) throw new IndexOutOfBoundsException("Cell outside tile");
        return detailed.get(index);
    }
    public int materialId(int x, int y, int z) { return materialIdAt(index(x, y, z)); }
    public int tint(int x, int y, int z) { return tintAt(index(x, y, z)); }
    public int light(int x, int y, int z) { return lightAt(index(x, y, z)); }
    public int layer(int x, int y, int z) { return layerAt(index(x, y, z)); }
    /** Exact merge identity: material, layer, directional light and tint/proxy color. */
    long surfaceKey(int index,int face){
        int metadata=cells.metadata[index],material=metadata&65535;
        int value=material==0?cells.color(index):cells.tint(index);
        int surface=(metadata&0x0300ffff)|(faceLight(index,face)<<16);
        return Integer.toUnsignedLong(value)|((long)surface<<32);
    }
    /** Operation-scoped, read-only access. Backing arrays remain private and never enter mutable scratch output. */
    static final class SurfaceView {
        private final PackedVoxelCells cells;
        private final long[] dense;
        private final long constant;
        private SurfaceView(PackedVoxelCells cells,long[] faces){
            this.cells=cells;dense=faces!=null&&faces.length>1?faces:null;
            constant=faces!=null&&faces.length==1?faces[0]:-1;
        }
        int light(int index,int face){
            return dense!=null?(int)(dense[index]>>>(face*8))&255:constant>=0?(int)(constant>>>(face*8))&255:cells.light(index);
        }
        long key(int index,int face){
            int metadata=cells.metadata[index],material=metadata&65535;
            int value=material==0?cells.color(index):MERGE_IGNORE_TINT?0:cells.tint(index);
            int light=MERGE_IGNORE_LIGHT?0:dense!=null?(int)(dense[index]>>>(face*8))&255:constant>=0?(int)(constant>>>(face*8))&255:(metadata>>>16)&255;
            return Integer.toUnsignedLong(value)|((long)((metadata&0x0300ffff)|(light<<16))<<32);
        }
    }
    SurfaceView surfaceView(){return new SurfaceView(cells,faceLights);}
    /** Measurement only (farfield.meshMergeIgnoreTint / IgnoreLight): greedy merging ignores tint or face light, so a merged quad takes its first cell's values. */
    public static final boolean MERGE_IGNORE_TINT=Boolean.getBoolean("farfield.meshMergeIgnoreTint"),MERGE_IGNORE_LIGHT=Boolean.getBoolean("farfield.meshMergeIgnoreLight");
    /** The packed cells themselves (package readers that scan every cell). */
    PackedVoxelCells packedCells() { return cells; }
    int colorAt(int index) { return cells.color(index); }
    int materialIdAt(int index) { return cells.material(index); }
    int tintAt(int index) { return cells.tint(index); }
    int lightAt(int index) { return cells.light(index); }
    int layerAt(int index) { return cells.layer(index); }
    int occlusionAt(int index) { return cells.occlusion(index); }
    int materialKeyCount() { return materialKeys.length; }
    String materialKeyAt(int index) { return materialKeys[index]; }
    int detailCellCount() { return detailCells.length; }
    int detailCellAt(int index) { return detailCells[index]; }

    /** Coordinates are grid cells, not blocks; indexing is x + z * width + y * width * depth. */
    public int color(int x, int y, int z) {
        return colorAt(index(x, y, z));
    }

    private int index(int x, int y, int z) {
        if (x < 0 || x >= width || y < 0 || y >= height || z < 0 || z >= depth) {
            throw new IndexOutOfBoundsException("Cell outside tile: " + x + ", " + y + ", " + z);
        }
        return x + z * width + y * width * depth;
    }

    /**
     * Doubles cell size, retaining any occupied child. RGB is the rounded mean of
     * occupied children; the fallback is opaque. Material/layer use majority
     * occupancy with top-first ties, tint averages the winning group, and each
     * light channel takes its maximum. Odd dimensions round upward. A bounded surface
     * patch budget preserves gaps, thin models and water over the conservative proxy channels.
     */
    public VoxelTile coarsen() {
        return coarsen(true);
    }
    private VoxelTile coarsen(boolean surfaces) {
        if (cellSize > MAX_CELL_SIZE / 2) {
            throw new IllegalStateException("Cannot further coarsen this tile");
        }
        int nextWidth = (width + 1) / 2;
        int nextHeight = (height + 1) / 2;
        int nextDepth = (depth + 1) / 2;
        if(knownEmpty)return new VoxelTile(chunkX,chunkZ,minY,nextWidth,nextHeight,nextDepth,cellSize*2);
        // Select the dense view once; reduction samples must not rediscover the storage mode for every face.
        long[] denseFaces=faceLights!=null&&faceLights.length>1?faceLights:null;
        long constantFaces=faceLights==UNIFORM_SCALAR_FACES?lightAt(0)*0x010101010101L
                :faceLights!=null&&faceLights.length==1&&faceLights[0]>=0?faceLights[0]:-1;
        var nextCells=new PackedVoxelCells(nextWidth*nextHeight*nextDepth);
        long[] nextFaces=faceLights==null?null:new long[nextCells.size()];
        byte[] nextDrops=!surfaces&&topDrops!=null?new byte[nextCells.size()]:null;
        boolean anyDrop=false;
        int[] childIndices = new int[8];
        float[] nextErrors=new float[8];
        for (int y = 0; y < nextHeight; y++) {
            for (int z = 0; z < nextDepth; z++) {
                for (int x = 0; x < nextWidth; x++) {
                    int red = 0;
                    int green = 0;
                    int blue = 0;
                    int occupied = 0;
                    int sky = 0, block = 0;
                    for (int dy = 0; dy < 2 && y * 2 + dy < height; dy++) {
                        for (int dz = 0; dz < 2 && z * 2 + dz < depth; dz++) {
                            for (int dx = 0; dx < 2 && x * 2 + dx < width; dx++) {
                                int child = x * 2 + dx + (z * 2 + dz) * width + (y * 2 + dy) * width * depth;
                                int color = colorAt(child);
                                if (color != 0) {
                                    childIndices[occupied] = child;
                                    red += (color >>> 16) & 255;
                                    green += (color >>> 8) & 255;
                                    blue += color & 255;
                                    occupied++;
                                    int light = lightAt(child);
                                    block = Math.max(block, light & 15);
                                    sky = Math.max(sky, light >>> 4);
                                }
                            }
                        }
                    }
                    if (occupied != 0) {
                        int color = 0xff000000
                                | ((red + occupied / 2) / occupied) << 16
                                | ((green + occupied / 2) / occupied) << 8
                                | ((blue + occupied / 2) / occupied);
                        int index = x + z * nextWidth + y * nextWidth * nextDepth;
                        if (nextDrops != null) {
                            int drop = coarsenFluidDrop(x, y, z);
                            if (drop != 0) { nextDrops[index] = (byte) Math.min(255, drop); anyDrop = true; }
                        }
                        int representative = childIndices[0], bestCount = -1;
                        for (int a = 0; a < occupied; a++) {
                            int candidate = childIndices[a], count = 0;
                            for (int b = 0; b < occupied; b++) {
                                int other = childIndices[b];
                                if (materialIdAt(candidate) == materialIdAt(other) && layerAt(candidate) == layerAt(other)) count++;
                            }
                            // Prefer the top sample on ties so a grass/dirt boundary
                            // does not become dirt merely because of palette ordering.
                            if (faceLights != null ? betterSurface(candidate, representative, count, bestCount) : count > bestCount || (count == bestCount
                                    && candidate / (width * depth) > representative / (width * depth))) {
                                representative = candidate;
                                bestCount = count;
                            }
                        }
                        int id = materialIdAt(representative), layer = layerAt(representative);
                        int nextOcclusion=reducedOcclusion(x,y,z,representative),nextLight=block|sky<<4,nextTint;
                        if (nextFaces != null) {
                            nextFaces[index] = reducedFaceLights(x, y, z, representative,denseFaces,constantFaces);
                            nextLight=lightAt(representative);
                        }
                        if (id == 0) nextTint = color;
                        else {
                            int alpha = 0, tr = 0, tg = 0, tb = 0, count = 0;
                            for (int a = 0; a < occupied; a++) {
                                int child = childIndices[a];
                                if (materialIdAt(child) != id || layerAt(child) != layer) continue;
                                int tint = tintAt(child);
                                alpha += tint >>> 24; tr += (tint >>> 16) & 255;
                                tg += (tint >>> 8) & 255; tb += tint & 255; count++;
                            }
                            nextTint = ((alpha + count / 2) / count << 24) | ((tr + count / 2) / count << 16)
                                    | ((tg + count / 2) / count << 8) | (tb + count / 2) / count;
                        }
                        nextCells.set(index,color,id,nextTint,nextLight,layer,nextOcclusion);
                    }
                    float loss=reductionError(x,y,z,occupied,childIndices,denseFaces,constantFaces);
                    int octant=(x*2>=nextWidth?1:0)|(y*2>=nextHeight?2:0)|(z*2>=nextDepth?4:0);
                    nextErrors[octant]=loss<0||nextErrors[octant]<0?-1:Math.max(nextErrors[octant],loss);
                }
            }
        }
        VoxelTile result=new VoxelTile(chunkX,chunkZ,minY,nextWidth,nextHeight,nextDepth,cellSize*2,
                nextCells,materialKeys,new int[0],QuadMesh.empty(),compactFaceLights(nextCells,nextFaces)).withLodErrors(nextErrors);
        if(anyDrop)result=result.withTopDrops(nextDrops);
        if(fluid!=null)result=result.withFluid(fluid.coarsen(false));
        if(surfaces)result=CoarseSurfaces.reduce(this,result);
        return result;
    }

    /** Mode top drop across occupied 2x2 sub-columns, breaking ties toward the highest surface (smallest drop). */
    public static int selectMajorityDrop(int[] colDrops,int count){
        if(count<=0)return 0;
        if(count==1)return colDrops[0];
        if(count==2)return Math.min(colDrops[0],colDrops[1]);
        int best=colDrops[0],bestFreq=-1;
        for(int i=0;i<count;i++){
            int d=colDrops[i],freq=0;
            for(int j=0;j<count;j++)if(colDrops[j]==d)freq++;
            if(freq>bestFreq||(freq==bestFreq&&d<best)){bestFreq=freq;best=d;}
        }
        return best;
    }

    private int coarsenFluidDrop(int x,int y,int z){
        int[] colDrops=new int[4];int count=0;boolean hasUpper=y*2+1<height;int plane=width*depth;
        for(int dz=0;dz<2&&z*2+dz<depth;dz++)for(int dx=0;dx<2&&x*2+dx<width;dx++){
            int lower=x*2+dx+(z*2+dz)*width+(y*2)*plane;
            int upper=hasUpper?lower+plane:-1;
            if(upper>=0&&colorAt(upper)!=0)colDrops[count++]=topDropAt(upper);
            else if(colorAt(lower)!=0)colDrops[count++]=cellSize+topDropAt(lower);
        }
        return selectMajorityDrop(colDrops,count);
    }

    /** Conservative geometry loss plus material/light/detail sensitivity, not a photometric guarantee. */
    private float reductionError(int x,int y,int z,int occupied,int[] children,long[] denseFaces,long constantFaces){
        float inherited=0;
        for(int dy=0;dy<2&&y*2+dy<height;dy++)for(int dz=0;dz<2&&z*2+dz<depth;dz++)for(int dx=0;dx<2&&x*2+dx<width;dx++){
            int sx=x*2+dx,sy=y*2+dy,sz=z*2+dz;
            float value=lodErrors[(sx*2>=width?1:0)|(sy*2>=height?2:0)|(sz*2>=depth?4:0)];
            if(value<0)return -1;inherited=Math.max(inherited,value);
        }
        if(occupied==0)return inherited;
        int samples=Math.min(2,width-x*2)*Math.min(2,height-y*2)*Math.min(2,depth-z*2);
        // Occupancy dilation can move a surface along all three axes of one source cell.
        if(occupied<samples)return inherited+1.733f*cellSize;
        float loss=0;
        int first=children[0];
        long firstLight=constantFaces>=0?constantFaces:denseFaces==null?lightAt(first):denseFaces[first];
        for(int i=0;i<occupied;i++){
            int child=children[i];
            if(materialIdAt(child)!=materialIdAt(first)||layerAt(child)!=layerAt(first))loss=Math.max(loss,1);
            if(occlusionAt(child)!=occlusionAt(first)||layerAt(child)!=0)loss=Math.max(loss,1);
            if(detailed.get(child)){
                if(occlusionAt(child)!=63)return inherited+1.733f*cellSize;
                loss=Math.max(loss,.25f);
            }
            if(tintAt(child)!=tintAt(first)||colorAt(child)!=colorAt(first))for(int shift=0;shift<32;shift+=8){
                loss=Math.max(loss,Math.abs(((tintAt(child)>>>shift)&255)-((tintAt(first)>>>shift)&255))/255f);
                loss=Math.max(loss,Math.abs(((colorAt(child)>>>shift)&255)-((colorAt(first)>>>shift)&255))/255f);
            }
            if(constantFaces<0){
                if(denseFaces==null){
                    int light=lightAt(child),previous=(int)firstLight;
                    // Six identical bytes: the same block/sky maxima would each be applied six times.
                    loss=Math.max(loss,Math.abs((light&15)-(previous&15))/15f);
                    loss=Math.max(loss,Math.abs((light>>>4)-(previous>>>4))/15f);
                }else{
                    long a=denseFaces[child],b=firstLight;
                    if(a!=b)for(int shift=0;shift<48;shift+=4)loss=Math.max(loss,Math.abs(((a>>>shift)&15)-((b>>>shift)&15))/15f);
                }
            }
        }
        return inherited+loss*cellSize;
    }

    /** Keep an opaque surface and its upper material before considering volume majority. */
    private boolean betterSurface(int candidate, int previous, int count, int bestCount) {
        int coverage = Integer.bitCount(occlusionAt(candidate)), priorCoverage = Integer.bitCount(occlusionAt(previous));
        if (coverage != priorCoverage) return coverage > priorCoverage;
        int y = candidate / (width * depth), priorY = previous / (width * depth);
        return y != priorY ? y > priorY : count > bestCount;
    }

    /** Average the four outward-facing samples; buried child light cannot brighten a surface. */
    private long reducedFaceLights(int x, int y, int z, int representative,long[] denseFaces,long constantFaces) {
        if(constantFaces>=0)return constantFaces;
        long packed = 0;
        int[] origin = {x * 2, y * 2, z * 2}, size = {width, height, depth};
        int[] point = new int[3];
        for (int face = 0; face < 6; face++) {
            int axis = face / 2, u = (axis + 1) % 3, v = (axis + 2) % 3;
            int block = 0, sky = 0, samples = 0;
            for (int dv = 0; dv < 2; dv++) for (int du = 0; du < 2; du++) {
                point[u] = origin[u] + du; point[v] = origin[v] + dv;
                if (point[u] >= size[u] || point[v] >= size[v]) continue;
                for (int step = 0; step < 2; step++) {
                    point[axis] = origin[axis] + ((face & 1) == 0 ? step : 1 - step);
                    if (point[axis] >= size[axis]) continue;
                    int child = point[0] + point[2] * width + point[1] * width * depth;
                    if (colorAt(child) == 0) continue;
                    int light=denseFaces==null?lightAt(child):(int)(denseFaces[child]>>>(face*8))&255;
                    block += light & 15; sky += light >>> 4; samples++; break;
                }
            }
            int light = samples == 0 ? denseFaces==null?lightAt(representative):(int)(denseFaces[representative]>>>(face*8))&255
                    : (block + samples / 2) / samples | ((sky + samples / 2) / samples) << 4;
            packed |= (long) light << (face * 8);
        }
        return packed;
    }

    /** A representative material cannot prove that holes in the other boundary children are opaque. */
    private int reducedOcclusion(int x, int y, int z, int representative) {
        int mask = occlusionAt(representative);
        int x0=x*2, y0=y*2, z0=z*2;
        int x1=Math.min(x0+1,width-1), y1=Math.min(y0+1,height-1), z1=Math.min(z0+1,depth-1);
        for (int face=0; face<6; face++) {
            int bit=1<<face;
            if ((mask&bit)==0) continue;
            boundary:
            for (int sy=y0; sy<=y1; sy++) for (int sz=z0; sz<=z1; sz++) for (int sx=x0; sx<=x1; sx++) {
                int coordinate=face/2==0?sx:face/2==1?sy:sz;
                int edge=switch(face){case 0->x0;case 1->x1;case 2->y0;case 3->y1;case 4->z0;default->z1;};
                if (coordinate!=edge) continue;
                int child=sx+sz*width+sy*width*depth;
                if (colorAt(child)==0 || (occlusionAt(child)&bit)==0) {
                    mask&=~bit;
                    break boundary;
                }
            }
        }
        return mask;
    }
}
