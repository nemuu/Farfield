package dev.farfield.lod;

import java.util.Arrays;
import java.util.Objects;
import java.util.TreeSet;
import java.util.HashMap;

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

    /** Emits packed greedy quads directly, without creating expanded positions or vertex colors. */
    public static QuadMesh quads(VoxelTile tile) {
        Objects.requireNonNull(tile, "tile");
        QuadMesh solid = quadsChannel(tile, tile);
        QuadMesh combined = tile.hasFluid() ? merge(solid, quadsChannel(tile.fluid(), tile)) : solid;
        return combined.spatiallyOrderTranslucent();
    }

    private static QuadMesh quadsChannel(VoxelTile tile, VoxelTile detailOwner) {
        int maskSize = Math.max(tile.width() * tile.height(),
                Math.max(tile.width() * tile.depth(), tile.height() * tile.depth()));
        int[] mask = new int[maskSize];
        String[] tileKeys = tile.materialKeys();
        boolean[] usedMaterials = new boolean[tileKeys.length];
        int count = packedRectangles(tile, detailOwner, mask, null, usedMaterials, null, null);
        QuadMesh details = tile.detailMesh();
        if ((long) count + details.quadCount() > QuadMesh.MAX_QUADS) {
            throw new IllegalArgumentException("Tile produces too many quads: " + count);
        }
        int total = count + details.quadCount();
        int[] words = new int[total * QuadMesh.WORDS_PER_QUAD];
        var usedKeys = new TreeSet<String>();
        usedKeys.add("");
        for (int i = 1; i < tileKeys.length; i++) if (usedMaterials[i]) usedKeys.add(tileKeys[i]);
        String[] detailKeys = details.materialKeys();
        for (int quad = 0; quad < details.quadCount(); quad++) usedKeys.add(detailKeys[details.materialId(quad)]);
        if (usedKeys.size() > VoxelTile.MAX_MATERIALS) throw new IllegalArgumentException("Combined mesh palette exceeds limit");
        String[] meshKeys = usedKeys.toArray(String[]::new);
        var meshIds = new HashMap<String, Integer>();
        for (int i = 0; i < meshKeys.length; i++) meshIds.put(meshKeys[i], i);
        int[] remap = new int[tileKeys.length];
        for (int i = 0; i < tileKeys.length; i++) remap[i] = meshIds.getOrDefault(tileKeys[i], 0);
        int[] coarseLights=tile.cellSize()>1?new int[count]:null;
        packedRectangles(tile, detailOwner, mask, words, null, remap, coarseLights);
        int[] detailWords = details.words();
        System.arraycopy(detailWords, 0, words, count * QuadMesh.WORDS_PER_QUAD, detailWords.length);
        for (int quad = 0; quad < details.quadCount(); quad++) {
            int offset = (count + quad) * QuadMesh.WORDS_PER_QUAD + 6;
            words[offset] = (words[offset] & 0xffff0000) | meshIds.get(detailKeys[details.materialId(quad)]);
        }
        boolean litCorners=false;
        for(int quad=0;quad<count;quad++)if((words[quad*QuadMesh.WORDS_PER_QUAD+6]&QuadMesh.COARSE_LIGHT_FLAG)!=0){litCorners=true;break;}
        int[] attributes = details.quadCount() == 0 && !litCorners ? new int[0] : new int[total * QuadMesh.CORNER_WORDS];
        if(litCorners)for(int quad=0;quad<count;quad++)if((words[quad*QuadMesh.WORDS_PER_QUAD+6]&QuadMesh.COARSE_LIGHT_FLAG)!=0){
            for(int corner=0;corner<4;corner++)attributes[quad*QuadMesh.CORNER_WORDS+corner]=words[quad*QuadMesh.WORDS_PER_QUAD+7];
            attributes[quad*QuadMesh.CORNER_WORDS+4]=coarseLights[quad];
        }
        for (int quad = 0; quad < details.quadCount(); quad++) details.copyCornerAttributes(quad, attributes, count + quad);
        return new QuadMesh(words, total, meshKeys, attributes);
    }

    private static QuadMesh merge(QuadMesh first, QuadMesh second) {
        if (second.quadCount() == 0) return first;
        if (first.quadCount() == 0) return second;
        int count = Math.addExact(first.quadCount(), second.quadCount());
        if (count > QuadMesh.MAX_QUADS) throw new IllegalArgumentException("Combined solid/fluid geometry exceeds limit");
        var keys = new TreeSet<String>();
        keys.addAll(Arrays.asList(first.materialKeys())); keys.addAll(Arrays.asList(second.materialKeys()));
        if (keys.size() > VoxelTile.MAX_MATERIALS) throw new IllegalArgumentException("Combined solid/fluid palette exceeds limit");
        String[] palette = keys.toArray(String[]::new);
        var ids = new HashMap<String, Integer>();
        for (int i = 0; i < palette.length; i++) ids.put(palette[i], i);
        int[] words = new int[count * QuadMesh.WORDS_PER_QUAD];
        int[] attributes = first.hasCornerAttributes() || second.hasCornerAttributes()
                ? new int[count * QuadMesh.CORNER_WORDS] : new int[0];
        int base = 0;
        for (QuadMesh mesh : new QuadMesh[]{first, second}) {
            int[] data = mesh.words(); String[] source = mesh.materialKeys();
            for (int quad = 0; quad < mesh.quadCount(); quad++) {
                int offset = quad * QuadMesh.WORDS_PER_QUAD + 6;
                data[offset] = (data[offset] & 0xffff0000) | ids.get(source[mesh.materialId(quad)]);
                if (attributes.length != 0) mesh.copyCornerAttributes(quad, attributes, base / QuadMesh.WORDS_PER_QUAD + quad);
            }
            System.arraycopy(data, 0, words, base, data.length); base += data.length;
        }
        return new QuadMesh(words, count, palette, attributes);
    }

    // Kept separate from the original expanded mesher so mesh() remains an independent
    // geometry reference. Both traversals greedily consume equal-color face masks.
    private static int packedRectangles(VoxelTile tile, VoxelTile detailOwner, int[] mask, int[] words,
                                        boolean[] usedMaterials, int[] remap, int[] coarseLights) {
        int[] dimensions = {tile.width(), tile.height(), tile.depth()};
        int count = 0;
        float[] corners = words == null ? null : new float[12];
        for (int face = 0; face < 6; face++) {
            int axis = face / 2;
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
                        int index = x + z * tile.width() + y * tile.width() * tile.depth();
                        mask[u + v * width] = !detailOwner.isDetailedCell(index) && tile.colorAt(index) != 0
                                && !solidOccludesFluid(tile, detailOwner, index, face)
                                && exposedMaterial(tile, detailOwner, x, y, z, index, face) ? index + 1 : 0;
                    }
                }
                for (int v = 0; v < height; v++) {
                    for (int u = 0; u < width;) {
                        int cell = mask[u + v * width] - 1;
                        if (cell < 0) {
                            u++;
                            continue;
                        }
                        int spanU = 1;
                        while (u + spanU < width && sameSurface(tile, cell, mask[u + spanU + v * width] - 1)) spanU++;
                        int spanV = 1;
                        rows:
                        while (v + spanV < height) {
                            for (int offset = 0; offset < spanU; offset++) {
                                if (!sameSurface(tile, cell, mask[u + offset + (v + spanV) * width] - 1)) break rows;
                            }
                            spanV++;
                        }
                        int material = tile.materialIdAt(cell);
                        if (usedMaterials != null) usedMaterials[material] = true;
                        if (words != null) {
                            int x = axis == 0 ? slice : uAxis == 0 ? u : v;
                            int y = axis == 1 ? slice : uAxis == 1 ? u : v;
                            int z = axis == 2 ? slice : uAxis == 2 ? u : v;
                            int sizeX = axis == 0 ? 1 : uAxis == 0 ? spanU : spanV;
                            int sizeY = axis == 1 ? 1 : uAxis == 1 ? spanU : spanV;
                            int sizeZ = axis == 2 ? 1 : uAxis == 2 ? spanU : spanV;
                            for (int corner = 0; corner < 4; corner++) {
                                int[] point = FACE_CORNERS[face][corner];
                                corners[corner * 3] = (float) ((long) x + point[0] * sizeX) * tile.cellSize();
                                corners[corner * 3 + 1] = (float) ((long) y + point[1] * sizeY) * tile.cellSize();
                                corners[corner * 3 + 2] = (float) ((long) z + point[2] * sizeZ) * tile.cellSize();
                            }
                            int color = material == 0 ? shade(tile.colorAt(cell), FACE_BRIGHTNESS[face]) : tile.tintAt(cell);
                            QuadMesh.writeQuad(words, count, corners, remap[material], tile.lightAt(cell),
                                    face, tile.layerAt(cell), color, false);
                            if(coarseLights!=null && material!=0) {
                                int lights=cornerLights(tile,detailOwner,face,slice,u,v,spanU,spanV);
                                if(lightRange(lights)>1) {
                                    words[count*QuadMesh.WORDS_PER_QUAD+6]|=QuadMesh.COARSE_LIGHT_FLAG;
                                    coarseLights[count]=lights;
                                }
                            }
                        }
                        count++;
                        for (int row = 0; row < spanV; row++) {
                            int start = u + (v + row) * width;
                            Arrays.fill(mask, start, start + spanU, 0);
                        }
                        u += spanU;
                    }
                }
            }
        }
        return count;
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
                int light=tile.lightAt(index);block+=light&15;sky+=(light>>>4)&15;samples++;
            }
            if(samples==0) {
                int centerU=Math.clamp(vertexU==u+spanU?vertexU-1:vertexU,0,axisSize(tile,uAxis)-1);
                int centerV=Math.clamp(vertexV==v+spanV?vertexV-1:vertexV,0,axisSize(tile,vAxis)-1);
                int x=axis==0?slice:uAxis==0?centerU:centerV;
                int y=axis==1?slice:uAxis==1?centerU:centerV;
                int z=axis==2?slice:uAxis==2?centerU:centerV;
                int fallback=tile.light(x,y,z);block=fallback&15;sky=(fallback>>>4)&15;samples=1;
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

    private static boolean sameSurface(VoxelTile tile, int first, int other) {
        if (other < 0 || tile.materialIdAt(first) != tile.materialIdAt(other)
                || tile.layerAt(first) != tile.layerAt(other) || tile.lightAt(first) != tile.lightAt(other)) return false;
        return tile.materialIdAt(first) == 0 ? tile.colorAt(first) == tile.colorAt(other) : tile.tintAt(first) == tile.tintAt(other);
    }

    private static boolean exposedMaterial(VoxelTile tile, VoxelTile detailOwner, int x, int y, int z, int index, int face) {
        int[] step = NEIGHBORS[face];
        int nx = x + step[0], ny = y + step[1], nz = z + step[2];
        if (nx < 0 || nx >= tile.width() || ny < 0 || ny >= tile.height() || nz < 0 || nz >= tile.depth()) return true;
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

    private static boolean solidOccludesFluid(VoxelTile channel, VoxelTile owner, int index, int face) {
        // Only a fully covered opaque boundary proves that this fluid plane is hidden.
        // Partial solid proxies retain water on their open sides and above their shape.
        return channel != owner && !owner.isDetailedCell(index)
                && owner.colorAt(index) != 0 && (owner.occlusionAt(index) & (1 << face)) != 0;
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
        if (nx < 0 || nx >= tile.width() || ny < 0 || ny >= tile.height() || nz < 0 || nz >= tile.depth()) return true;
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
