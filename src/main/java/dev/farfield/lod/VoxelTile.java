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
    private final int[] colors;
    private final String[] materialKeys;
    private final int[] materialIds;
    private final int[] tints;
    private final byte[] lights;
    private final byte[] layers;
    private final byte[] occlusionMasks;
    private final long[] faceLights;
    private final int[] detailCells;
    private final java.util.BitSet detailed;
    private final QuadMesh detailMesh;
    private final VoxelTile fluid;
    /** Accumulated reduction loss in block units, per octant; -1 is legacy/unknown. */
    private final float[] lodErrors;
    private final boolean knownEmpty;
    private static final int[] EMPTY_INTS_4096=new int[4096],EMPTY_INTS_512=new int[512];
    private static final byte[] EMPTY_BYTES_4096=new byte[4096],EMPTY_BYTES_512=new byte[512];
    private static final float[] EMPTY_ERRORS=new float[8];
    /** A certificate, never inferred from a zero-face mesh. Shared channels are private and immutable. */
    public static VoxelTile emptyBrick(int chunkX,int chunkZ,int minY,int cellSize){
        return new VoxelTile(chunkX,chunkZ,minY,16,16,16,cellSize);
    }
    private VoxelTile(int chunkX,int chunkZ,int minY,int width,int height,int depth,int cellSize){
        int count=checkedCellCount(width,height,depth,cellSize);
        this.chunkX=chunkX;this.chunkZ=chunkZ;this.minY=minY;this.width=width;this.height=height;this.depth=depth;this.cellSize=cellSize;
        colors=count==4096?EMPTY_INTS_4096:count==512?EMPTY_INTS_512:new int[count];materialIds=colors;tints=colors;
        lights=count==4096?EMPTY_BYTES_4096:count==512?EMPTY_BYTES_512:new byte[count];layers=lights;occlusionMasks=lights;
        materialKeys=new String[]{""};detailCells=new int[0];detailed=new java.util.BitSet();detailMesh=QuadMesh.empty();
        fluid=null;faceLights=null;lodErrors=EMPTY_ERRORS;knownEmpty=true;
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
        int count = checkedCellCount(width, height, depth, cellSize);
        Objects.requireNonNull(colors, "colors");
        if (colors.length != count) {
            throw new IllegalArgumentException("Expected " + count + " colors, got " + colors.length);
        }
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
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.minY = minY;
        this.width = width;
        this.height = height;
        this.depth = depth;
        this.cellSize = cellSize;
        this.fluid = null;
        this.knownEmpty = false;
        this.lodErrors = new float[8];
        this.faceLights = null;
        this.colors = colors.clone();
        this.materialKeys = checkedMaterialKeys(materialKeys);
        if (colorOnly) {
            this.materialIds = new int[count];
            this.tints = this.colors.clone();
            this.lights = new byte[count];
            for (int i = 0; i < count; i++) if (this.colors[i] != 0) this.lights[i] = (byte) 0xf0;
            this.layers = new byte[count];
        } else {
            Objects.requireNonNull(materialIds, "materialIds");
            Objects.requireNonNull(tints, "tints");
            Objects.requireNonNull(lights, "lights");
            Objects.requireNonNull(layers, "layers");
            if (materialIds.length != count || tints.length != count || lights.length != count || layers.length != count) {
                throw new IllegalArgumentException("Every voxel channel must match the cell count");
            }
            this.materialIds = materialIds.clone();
            this.tints = tints.clone();
            this.lights = lights.clone();
            this.layers = layers.clone();
            for (int i = 0; i < count; i++) {
                if (this.materialIds[i] < 0 || this.materialIds[i] >= this.materialKeys.length
                        || Byte.toUnsignedInt(this.layers[i]) > 2) {
                    throw new IllegalArgumentException("Invalid material or render layer at cell " + i);
                }
            }
        }
        if (occlusionMasks != null && occlusionMasks.length != count)
            throw new IllegalArgumentException("Occlusion channel must match cell count");
        this.occlusionMasks = occlusionMasks == null ? new byte[count] : occlusionMasks.clone();
        for (int i = 0; i < count; i++) {
            if (occlusionMasks == null && this.colors[i] != 0 && this.layers[i] == 0) this.occlusionMasks[i] = 63;
            if (Byte.toUnsignedInt(this.occlusionMasks[i]) > 63)
                throw new IllegalArgumentException("Invalid face occlusion mask");
        }
    }

    private VoxelTile(VoxelTile solid, VoxelTile fluid) {
        this(solid, fluid, solid.faceLights);
    }
    private VoxelTile(VoxelTile solid, VoxelTile fluid, long[] faceLights) {
        this(solid,fluid,faceLights,solid.lodErrors);
    }
    private VoxelTile(VoxelTile solid, VoxelTile fluid, long[] faceLights,float[] lodErrors) {
        if (fluid != null && (fluid.fluid != null || fluid.hasDetails()
                || fluid.chunkX != solid.chunkX || fluid.chunkZ != solid.chunkZ || fluid.minY != solid.minY
                || fluid.width != solid.width || fluid.height != solid.height || fluid.depth != solid.depth
                || fluid.cellSize != solid.cellSize)) {
            throw new IllegalArgumentException("Fluid must be a matching, single-channel grid without detail patches");
        }
        this.chunkX = solid.chunkX; this.chunkZ = solid.chunkZ; this.minY = solid.minY;
        this.width = solid.width; this.height = solid.height; this.depth = solid.depth; this.cellSize = solid.cellSize;
        this.colors = solid.colors; this.materialKeys = solid.materialKeys; this.materialIds = solid.materialIds;
        this.tints = solid.tints; this.lights = solid.lights; this.layers = solid.layers;
        this.occlusionMasks = solid.occlusionMasks;
        this.faceLights = faceLights;
        this.detailCells = solid.detailCells; this.detailed = solid.detailed; this.detailMesh = solid.detailMesh;
        this.fluid = fluid;
        this.lodErrors=lodErrors;
        this.knownEmpty=solid.knownEmpty&&fluid==null&&zeroErrors(lodErrors);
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
        if (values.length != colors.length) throw new IllegalArgumentException("Face light channel must match cell count");
        for (long value : values) if ((value >>> 48) != 0) throw new IllegalArgumentException("Invalid face light bits");
        return new VoxelTile(this, fluid, values.clone());
    }
    public boolean hasFaceLights() { return faceLights != null; }
    public long[] faceLights() { return faceLights == null ? null : faceLights.clone(); }
    public long packedFaceLights(int index) {
        return faceLights == null ? lightAt(index) * 0x010101010101L : faceLights[index];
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
        int[] nextColors = new int[count], nextIds = new int[count], nextTints = new int[count];
        byte[] nextLights = new byte[count], nextLayers = new byte[count], nextOcclusion = new byte[count];
        int plane = width * depth;
        for (int y = 0; y < cellCount; y++) {
            long sourceY = (long) firstCellY + y;
            if (sourceY < 0 || sourceY >= height) continue;
            int source = (int) sourceY * plane, target = y * plane;
            System.arraycopy(colors, source, nextColors, target, plane);
            System.arraycopy(materialIds, source, nextIds, target, plane);
            System.arraycopy(tints, source, nextTints, target, plane);
            System.arraycopy(lights, source, nextLights, target, plane);
            System.arraycopy(layers, source, nextLayers, target, plane);
            System.arraycopy(occlusionMasks, source, nextOcclusion, target, plane);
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
        VoxelTile result = new VoxelTile(chunkX, chunkZ, nextMinY, width, cellCount, depth, cellSize,
                nextColors, materialKeys, nextIds, nextTints, nextLights, nextLayers, nextDetails, nextMesh, nextOcclusion);
        float[] sliceErrors=new float[8];java.util.Arrays.fill(sliceErrors,channelLodError());result=result.withLodErrors(sliceErrors);
        if (faceLights != null) {
            long[] nextFaces = new long[count];
            for (int y = 0; y < cellCount; y++) {
                int sourceY = firstCellY + y;
                if (sourceY >= 0 && sourceY < height)
                    System.arraycopy(faceLights, sourceY * width * depth, nextFaces, y * width * depth, width * depth);
            }
            result = result.withFaceLights(nextFaces);
        }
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

    public int[] colors() { return colors.clone(); }
    public String[] materialKeys() { return materialKeys.clone(); }
    public int[] materialIds() { return materialIds.clone(); }
    public int[] tints() { return tints.clone(); }
    public byte[] lights() { return lights.clone(); }
    public byte[] layers() { return layers.clone(); }
    public byte[] occlusionMasks() { return occlusionMasks.clone(); }
    public int occlusionMask(int x, int y, int z) { return Byte.toUnsignedInt(occlusionMasks[index(x, y, z)]); }
    public int[] detailCells() { return detailCells.clone(); }
    public QuadMesh detailMesh() { return detailMesh; }
    public VoxelTile withSurfacePatches(int[] cells,QuadMesh mesh){
        var result=new VoxelTile(chunkX,chunkZ,minY,width,height,depth,cellSize,colors,materialKeys,materialIds,tints,lights,layers,cells,mesh,occlusionMasks)
                .withFaceLights(faceLights).withLodErrors(lodErrors);
        return fluid==null?result:result.withFluid(fluid);
    }
    public boolean hasDetails() { return detailCells.length != 0; }
    public boolean isDetailedCell(int index) {
        if (index < 0 || index >= colors.length) throw new IndexOutOfBoundsException("Cell outside tile");
        return detailed.get(index);
    }
    public int materialId(int x, int y, int z) { return materialIds[index(x, y, z)]; }
    public int tint(int x, int y, int z) { return tints[index(x, y, z)]; }
    public int light(int x, int y, int z) { return Byte.toUnsignedInt(lights[index(x, y, z)]); }
    public int layer(int x, int y, int z) { return Byte.toUnsignedInt(layers[index(x, y, z)]); }
    int colorAt(int index) { return colors[index]; }
    int materialIdAt(int index) { return materialIds[index]; }
    int tintAt(int index) { return tints[index]; }
    int lightAt(int index) { return Byte.toUnsignedInt(lights[index]); }
    int layerAt(int index) { return Byte.toUnsignedInt(layers[index]); }
    int occlusionAt(int index) { return Byte.toUnsignedInt(occlusionMasks[index]); }
    int materialKeyCount() { return materialKeys.length; }
    String materialKeyAt(int index) { return materialKeys[index]; }
    int detailCellCount() { return detailCells.length; }
    int detailCellAt(int index) { return detailCells[index]; }

    /** Coordinates are grid cells, not blocks; indexing is x + z * width + y * width * depth. */
    public int color(int x, int y, int z) {
        return colors[index(x, y, z)];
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
        int[] nextColors = new int[nextWidth * nextHeight * nextDepth];
        int[] nextIds = new int[nextColors.length];
        int[] nextTints = new int[nextColors.length];
        byte[] nextLights = new byte[nextColors.length];
        byte[] nextLayers = new byte[nextColors.length];
        byte[] nextOcclusion = new byte[nextColors.length];
        long[] nextFaces = faceLights == null ? null : new long[nextColors.length];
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
                                int color = colors[child];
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
                        nextColors[index] = color;
                        int representative = childIndices[0], bestCount = -1;
                        for (int a = 0; a < occupied; a++) {
                            int candidate = childIndices[a], count = 0;
                            for (int b = 0; b < occupied; b++) {
                                int other = childIndices[b];
                                if (materialIds[candidate] == materialIds[other] && layers[candidate] == layers[other]) count++;
                            }
                            // Prefer the top sample on ties so a grass/dirt boundary
                            // does not become dirt merely because of palette ordering.
                            if (faceLights != null ? betterSurface(candidate, representative, count, bestCount) : count > bestCount || (count == bestCount
                                    && candidate / (width * depth) > representative / (width * depth))) {
                                representative = candidate;
                                bestCount = count;
                            }
                        }
                        int id = materialIds[representative], layer = layerAt(representative);
                        nextIds[index] = id;
                        nextLayers[index] = (byte) layer;
                        nextOcclusion[index] = (byte) reducedOcclusion(x, y, z, representative);
                        nextLights[index] = (byte) (block | sky << 4);
                        if (nextFaces != null) {
                            nextFaces[index] = reducedFaceLights(x, y, z, representative);
                            nextLights[index] = lights[representative];
                        }
                        if (id == 0) nextTints[index] = color;
                        else {
                            int alpha = 0, tr = 0, tg = 0, tb = 0, count = 0;
                            for (int a = 0; a < occupied; a++) {
                                int child = childIndices[a];
                                if (materialIds[child] != id || layerAt(child) != layer) continue;
                                int tint = tints[child];
                                alpha += tint >>> 24; tr += (tint >>> 16) & 255;
                                tg += (tint >>> 8) & 255; tb += tint & 255; count++;
                            }
                            nextTints[index] = ((alpha + count / 2) / count << 24) | ((tr + count / 2) / count << 16)
                                    | ((tg + count / 2) / count << 8) | (tb + count / 2) / count;
                        }
                    }
                    float loss=reductionError(x,y,z,occupied,childIndices);
                    int octant=(x*2>=nextWidth?1:0)|(y*2>=nextHeight?2:0)|(z*2>=nextDepth?4:0);
                    nextErrors[octant]=loss<0||nextErrors[octant]<0?-1:Math.max(nextErrors[octant],loss);
                }
            }
        }
        VoxelTile result = new VoxelTile(chunkX, chunkZ, minY, nextWidth, nextHeight, nextDepth,
                cellSize * 2, nextColors, materialKeys, nextIds, nextTints, nextLights, nextLayers,
                new int[0], QuadMesh.empty(), nextOcclusion).withLodErrors(nextErrors);
        if (nextFaces != null) result = result.withFaceLights(nextFaces);
        if(fluid!=null)result=result.withFluid(fluid.coarsen(false));
        if(surfaces)result=CoarseSurfaces.reduce(this,result);
        return result;
    }

    /** Conservative geometry loss plus material/light/detail sensitivity, not a photometric guarantee. */
    private float reductionError(int x,int y,int z,int occupied,int[] children){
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
        long firstLight=packedFaceLights(first);
        for(int i=0;i<occupied;i++){
            int child=children[i];
            if(materialIds[child]!=materialIds[first]||layers[child]!=layers[first])loss=Math.max(loss,1);
            if(occlusionMasks[child]!=occlusionMasks[first]||layers[child]!=0)loss=Math.max(loss,1);
            if(detailed.get(child)){
                if(occlusionMasks[child]!=63)return inherited+1.733f*cellSize;
                loss=Math.max(loss,.25f);
            }
            if(tints[child]!=tints[first]||colors[child]!=colors[first])for(int shift=0;shift<32;shift+=8){
                loss=Math.max(loss,Math.abs(((tints[child]>>>shift)&255)-((tints[first]>>>shift)&255))/255f);
                loss=Math.max(loss,Math.abs(((colors[child]>>>shift)&255)-((colors[first]>>>shift)&255))/255f);
            }
            long a=packedFaceLights(child),b=firstLight;
            if(a!=b)
            for(int shift=0;shift<48;shift+=4)loss=Math.max(loss,Math.abs(((a>>>shift)&15)-((b>>>shift)&15))/15f);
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
    private long reducedFaceLights(int x, int y, int z, int representative) {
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
                    if (colors[child] == 0) continue;
                    int light = faceLight(child, face); block += light & 15; sky += light >>> 4; samples++; break;
                }
            }
            int light = samples == 0 ? faceLight(representative, face)
                    : (block + samples / 2) / samples | ((sky + samples / 2) / samples) << 4;
            packed |= (long) light << (face * 8);
        }
        return packed;
    }

    /** A representative material cannot prove that holes in the other boundary children are opaque. */
    private int reducedOcclusion(int x, int y, int z, int representative) {
        int mask = Byte.toUnsignedInt(occlusionMasks[representative]);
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
                if (colors[child]==0 || (Byte.toUnsignedInt(occlusionMasks[child])&bit)==0) {
                    mask&=~bit;
                    break boundary;
                }
            }
        }
        return mask;
    }
}
