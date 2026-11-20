package dev.farfield.client.facts;

import dev.farfield.client.material.MaterialResolver;
import dev.farfield.lod.QuadMesh;
import dev.farfield.lod.TileMesher;
import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.ids.IdNode;
import dev.farfield.lod.ids.IdWorld;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

/**
 * Unified bitmask culling + L1-cached slice binary greedy mesher for L0 windows (16³ and 32³) and coarse ID bricks.
 * Skips lighting, material binding, and tint lookups for all interior/occluded cells and non-exposed faces.
 */
final class BinaryIdMesher {
    private static final int EMPTY = IdWorld.EMPTY_STATE, UNKNOWN = IdNode.UNKNOWN;

    @FunctionalInterface
    interface WindowTintResolver {
        MaterialResolver.CaptureMaterial resolve(int stateId, int biome, boolean fluid);
    }

    private static final class ThreadScratch {
        final TileMesher.BinaryIdContext ctx = new TileMesher.BinaryIdContext();
        int[] materials = new int[0];
        final int[] matPerCell = new int[4096], tintPerCell = new int[4096];
    }

    private static final ThreadLocal<ThreadScratch> SCRATCH = ThreadLocal.withInitial(ThreadScratch::new);

    private BinaryIdMesher() {}

    static QuadMesh meshWindow(
            int side,
            LodNodeKey key,
            int[] window,
            TerrainRebaker.IdBakeTable.View v,
            int[] noise16,
            int[][] noise32,
            boolean sky,
            boolean meshOnly,
            WindowTintResolver tintResolver,
            BooleanSupplier cancelled) {
        int[] flags = v.flags(), dColor = v.color(), dTint = v.tint(), dLayerOcc = v.layerOcc(),
                dLight = v.light(), fColor = v.fColor(), fTint = v.fTint(), fLayerOcc = v.fLayerOcc(),
                fLight = v.fLight(), fluidType = v.fluidType(), dCover = v.cover();
        String[] keys = v.key(), fKeys = v.fKey();

        var ts = SCRATCH.get();
        var ctx = ts.ctx;
        ctx.reset(side, 1, false);
        int n2 = flags.length * 2;
        int[] materials = ts.materials;
        if (materials.length < flags.length * 8) {
            materials = new int[flags.length * 8];
            ts.materials = materials;
        }
        Arrays.fill(materials, 0, n2, -1);
        Arrays.fill(materials, n2, n2 * 2, Integer.MIN_VALUE);

        final int W = side + 2, P = W * W, flagsLen = flags.length;
        final long[] present = ctx.present, fluidRows = ctx.fluidRows, domFluidRows = ctx.domFluidRows;
        final long[] occ0 = ctx.occ[0], occ1 = ctx.occ[1], occ2 = ctx.occ[2],
                occ3 = ctx.occ[3], occ4 = ctx.occ[4], occ5 = ctx.occ[5];

        final int FLAG_SKIP = TerrainRebaker.IdBakeTable.SKIP, FLAG_FULL_OPAQUE = TerrainRebaker.IdBakeTable.FULL_OPAQUE;
        boolean anySolid = false, anyFluid = false, hasTranslucentSolid = false;
        int singlePureFluidId = -1, domFluidId = -1;
        boolean singlePureFluid = true;
        for (int y = 0; y < side; y++) {
            if ((y & 7) == 0 && cancelled != null && cancelled.getAsBoolean()) {
                throw new java.util.concurrent.CancellationException("Obsolete terrain mesh");
            }
            int yPad = (y + 1) * W, yWin = (y + 1) * P + 1;
            for (int z = 0; z < side; z++) {
                int padRow = yPad + z + 1, zWin = yWin + (z + 1) * W;
                long pRow = 0L, fullRow = 0L, r0 = 0L, r1 = 0L, r2 = 0L, r3 = 0L, r4 = 0L, r5 = 0L, flRow = 0L, domRow = 0L;
                for (int x = 0; x < side; x++) {
                    int cell = window[zWin + x];
                    if (cell == UNKNOWN) continue;
                    int id = cell >>> 8;
                    if (id >= flagsLen) return null;
                    int f = flags[id];
                    if ((f & FLAG_SKIP) != 0) continue;
                    if ((f & FLAG_FULL_OPAQUE) != 0) {
                        long bit = 1L << (x + 1);
                        pRow |= bit;
                        fullRow |= bit;
                        continue;
                    }
                    if (f == 0 || (f & TerrainRebaker.IdBakeTable.MISSING) != 0) return null;
                    if ((f & TerrainRebaker.IdBakeTable.FLUID) != 0) {
                        flRow |= 1L << x;
                        anyFluid = true;
                        if (domFluidId < 0 && (f & TerrainRebaker.IdBakeTable.SOLID) == 0 && (fLayerOcc[id] & 3) == 2) {
                            domFluidId = id;
                        }
                        if (id == domFluidId) {
                            domRow |= 1L << x;
                        }
                        if (singlePureFluid) {
                            if (singlePureFluidId < 0) {
                                if ((f & TerrainRebaker.IdBakeTable.SOLID) == 0 && (fLayerOcc[id] & 3) == 2) singlePureFluidId = id;
                                else singlePureFluid = false;
                            } else if (id != singlePureFluidId) {
                                singlePureFluid = false;
                            }
                        }
                    }
                    if ((f & TerrainRebaker.IdBakeTable.PROXY) != 0) {
                        pRow |= 1L << (x + 1);
                    } else if ((f & TerrainRebaker.IdBakeTable.SOLID) != 0) {
                        long bit = 1L << (x + 1);
                        pRow |= bit;
                        int lo = dLayerOcc[id];
                        if ((lo & 3) == 2) hasTranslucentSolid = true;
                        int o = (lo >>> 8) & 63;
                        if (o == 63) {
                            fullRow |= bit;
                        } else if (o != 0) {
                            if ((o & 1) != 0) r0 |= bit;
                            if ((o & 2) != 0) r1 |= bit;
                            if ((o & 4) != 0) r2 |= bit;
                            if ((o & 8) != 0) r3 |= bit;
                            if ((o & 16) != 0) r4 |= bit;
                            if ((o & 32) != 0) r5 |= bit;
                        }
                    }
                }
                if (pRow != 0L) {
                    present[padRow] = pRow;
                    anySolid = true;
                }
                if (fullRow != 0L || (r0 | r1 | r2 | r3 | r4 | r5) != 0L) {
                    occ0[padRow] = fullRow | r0;
                    occ1[padRow] = fullRow | r1;
                    occ2[padRow] = fullRow | r2;
                    occ3[padRow] = fullRow | r3;
                    occ4[padRow] = fullRow | r4;
                    occ5[padRow] = fullRow | r5;
                }
                if (flRow != 0L) fluidRows[y * side + z] = flRow;
                if (domRow != 0L) domFluidRows[y * side + z] = domRow;
            }
        }
        if (!anySolid && !anyFluid) return QuadMesh.empty();

        boolean checkCover = meshOnly && TileMesher.usesGridBoundaryCover();
        if (anySolid && checkCover) {
            applyBoundaryCoverMasks(side, window, dCover, occ0, occ1, occ2, occ3, occ4, occ5);
        }

        int unknownLight = sky ? 0xF0 : 0;
        if (anySolid) {
            extractVisibleSolidFaces(side, ctx, present, occ0, occ1, occ2, occ3, occ4, occ5);
            mergeWindowSolidFaces(side, window, flags, dColor, dTint, dLayerOcc, dLight, keys,
                    noise16, noise32, unknownLight, hasTranslucentSolid, materials, n2, ctx, tintResolver, cancelled);
        }
        if (anyFluid) {
            meshWindowFluid(side, window, flags, dLayerOcc, fColor, fTint, fLayerOcc, fLight, fKeys, fluidType,
                    noise16, noise32, unknownLight, singlePureFluid ? singlePureFluidId : -1, domFluidId,
                    materials, n2, ctx, tintResolver, cancelled);
        }
        return ctx.finish(anyFluid);
    }

    private static void applyBoundaryCoverMasks(
            int side, int[] window, int[] dCover,
            long[] occ0, long[] occ1, long[] occ2, long[] occ3, long[] occ4, long[] occ5) {
        final int W = side + 2, P = W * W, covLen = dCover.length;
        for (int y = 0; y < side; y++) {
            int yPad = (y + 1) * W, yWin = (y + 1) * P + 1;
            for (int z = 0; z < side; z++) {
                int zWin = yWin + (z + 1) * W, padRow = yPad + z + 1;
                int wc = window[zWin - 1];
                if (wc != UNKNOWN) {
                    int id = wc >>> 8;
                    if (id < covLen && (dCover[id] & 2) != 0) occ1[padRow] |= 1L;
                }
                int ec = window[zWin + side];
                if (ec != UNKNOWN) {
                    int id = ec >>> 8;
                    if (id < covLen && (dCover[id] & 1) != 0) occ0[padRow] |= 1L << (side + 1);
                }
            }
        }
        for (int z = 0; z < side; z++) {
            int zWin = (z + 1) * W + 1;
            for (int x = 0; x < side; x++) {
                int dc = window[zWin + x];
                if (dc != UNKNOWN) {
                    int id = dc >>> 8;
                    if (id < covLen && (dCover[id] & 8) != 0) occ3[z + 1] |= 1L << (x + 1);
                }
                int uc = window[(side + 1) * P + zWin + x];
                if (uc != UNKNOWN) {
                    int id = uc >>> 8;
                    if (id < covLen && (dCover[id] & 4) != 0) occ2[(side + 1) * W + z + 1] |= 1L << (x + 1);
                }
            }
        }
        for (int y = 0; y < side; y++) {
            int yWin = (y + 1) * P + 1, yPad = (y + 1) * W;
            for (int x = 0; x < side; x++) {
                int nc = window[yWin + x];
                if (nc != UNKNOWN) {
                    int id = nc >>> 8;
                    if (id < covLen && (dCover[id] & 32) != 0) occ5[yPad] |= 1L << (x + 1);
                }
                int sc = window[yWin + (side + 1) * W + x];
                if (sc != UNKNOWN) {
                    int id = sc >>> 8;
                    if (id < covLen && (dCover[id] & 16) != 0) occ4[yPad + side + 1] |= 1L << (x + 1);
                }
            }
        }
    }

    private static void extractVisibleSolidFaces(
            int side, TileMesher.BinaryIdContext ctx, long[] present,
            long[] occ0, long[] occ1, long[] occ2, long[] occ3, long[] occ4, long[] occ5) {
        final int W = side + 2;
        final long[] f0 = ctx.faces[0], f1 = ctx.faces[1], f2 = ctx.faces[2],
                f3 = ctx.faces[3], f4 = ctx.faces[4], f5 = ctx.faces[5];
        int sm0 = 0, sm1 = 0, sm2 = 0, sm3 = 0, sm4 = 0, sm5 = 0;
        for (int y = 0; y < side; y++) {
            int yPad = (y + 1) * W;
            long yBit = 1L << y;
            for (int z = 0; z < side; z++) {
                int padRow = yPad + z + 1;
                long p = present[padRow];
                if (p == 0L) continue;
                long core = p >>> 1;
                long v0 = core & ~occ1[padRow];
                long v1 = core & ~(occ0[padRow] >>> 2);
                long v2 = core & ~(occ3[padRow - W] >>> 1);
                long v3 = core & ~(occ2[padRow + W] >>> 1);
                long v4 = core & ~(occ5[padRow - 1] >>> 1);
                long v5 = core & ~(occ4[padRow + 1] >>> 1);
                while (v0 != 0L) {
                    int x = Long.numberOfTrailingZeros(v0); v0 &= v0 - 1;
                    f0[x * side + z] |= yBit; sm0 |= 1 << x;
                }
                while (v1 != 0L) {
                    int x = Long.numberOfTrailingZeros(v1); v1 &= v1 - 1;
                    f1[x * side + z] |= yBit; sm1 |= 1 << x;
                }
                long zBit = 1L << z;
                while (v2 != 0L) {
                    int x = Long.numberOfTrailingZeros(v2); v2 &= v2 - 1;
                    f2[y * side + x] |= zBit; sm2 |= 1 << y;
                }
                while (v3 != 0L) {
                    int x = Long.numberOfTrailingZeros(v3); v3 &= v3 - 1;
                    f3[y * side + x] |= zBit; sm3 |= 1 << y;
                }
                if (v4 != 0L) { f4[z * side + y] = v4; sm4 |= 1 << z; }
                if (v5 != 0L) { f5[z * side + y] = v5; sm5 |= 1 << z; }
            }
        }
        ctx.faceSliceMask[0] = sm0; ctx.faceSliceMask[1] = sm1;
        ctx.faceSliceMask[2] = sm2; ctx.faceSliceMask[3] = sm3;
        ctx.faceSliceMask[4] = sm4; ctx.faceSliceMask[5] = sm5;
    }

    private static void mergeWindowSolidFaces(
            int side, int[] window, int[] flags, int[] dColor, int[] dTint, int[] dLayerOcc, int[] dLight, String[] keys,
            int[] noise16, int[][] noise32, int unknownLight, boolean hasTranslucentSolid,
            int[] materials, int n2, TileMesher.BinaryIdContext ctx, WindowTintResolver tintResolver,
            BooleanSupplier cancelled) {
        final int W = side + 2, P = W * W;
        final long[] sliceKeys = ctx.sliceKeys;
        final int[] sliceMetas = ctx.sliceMetas, sliceColors = ctx.sliceColors;
        for (int f = 0; f < 6; f++) {
            int sm = ctx.faceSliceMask[f];
            if (sm == 0) continue;
            if (cancelled != null && cancelled.getAsBoolean()) {
                throw new java.util.concurrent.CancellationException("Obsolete terrain mesh");
            }
            int stepOff = stepOffset(f, W, P);
            int axis = f >>> 1;
            int atStep = axis == 0 ? P : (axis == 1 ? W : 1);
            int sx = stepX(f), sy = stepY(f), sz = stepZ(f);
            long[] rows = ctx.faces[f];
            while (sm != 0) {
                int slice = Integer.numberOfTrailingZeros(sm); sm &= sm - 1;
                int rowBase = slice * side;
                boolean atInnerBoundary = (f & 1) == 0 ? slice == 0 : slice == side - 1;
                int vMask = 0;
                for (int v = 0; v < side; v++) {
                    long bits = rows[rowBase + v];
                    if (bits == 0L) continue;
                    int vOff = v * side;
                    int atBase = axis == 0 ? (P + (v + 1) * W + slice + 1)
                            : (axis == 1 ? ((slice + 1) * P + W + v + 1) : ((v + 1) * P + (slice + 1) * W + 1));
                    long kept = bits;
                    while (bits != 0L) {
                        int u = Long.numberOfTrailingZeros(bits); bits &= bits - 1;
                        int x = axis == 0 ? slice : (axis == 1 ? v : u);
                        int y = axis == 0 ? u : (axis == 1 ? slice : v);
                        int z = axis == 0 ? v : (axis == 1 ? u : slice);
                        int at = atBase + u * atStep;
                        int cell = window[at], id = cell >>> 8, flg = flags[id];
                        int mat, tint, layer, unshaded, faceLight;
                        if ((flg & TerrainRebaker.IdBakeTable.PROXY) != 0) {
                            mat = ctx.bindMaterial("");
                            tint = -1;
                            layer = 0;
                            unshaded = dColor[id];
                            faceLight = cell & 255;
                        } else {
                            int lo = dLayerOcc[id];
                            layer = lo & 3;
                            unshaded = dColor[id];
                            long mt = resolveWindowMat(id, false, x, y, z, flg, keys, dTint,
                                    noise16, noise32, materials, n2, ctx, tintResolver);
                            mat = (int) (mt >>> 32);
                            tint = (int) mt;
                            if (hasTranslucentSolid && layer == 2 && !atInnerBoundary) {
                                int nb = window[at + stepOff];
                                if (nb != UNKNOWN && !solidTranslucentExposed(id, mat, unshaded, nb,
                                        x + sx, y + sy, z + sz, flags, dColor, dTint, dLayerOcc,
                                        keys, noise16, noise32, materials, n2, ctx, tintResolver)) {
                                    kept &= ~(1L << u);
                                    continue;
                                }
                            }
                            if (ctx.isEmptyFace(mat, f)) {
                                kept &= ~(1L << u);
                                continue;
                            }
                            int li = dLight[id];
                            int raw = (li & 16) != 0 ? lightOf(window[at + stepOff], unknownLight) : (cell & 255);
                            faceLight = (raw & 240) | Math.max(li & 15, raw & 15);
                        }
                        int idx = vOff + u;
                        sliceKeys[idx] = TileMesher.binarySurfaceKey(mat, unshaded, tint, layer, faceLight);
                        sliceMetas[idx] = mat | (faceLight << 16) | (f << 24) | (layer << 27);
                        sliceColors[idx] = mat == 0 ? TileMesher.shadeFaceColor(unshaded, f) : tint;
                    }
                    rows[rowBase + v] = kept;
                    if (kept != 0L) vMask |= 1 << v;
                }
                if (vMask != 0) ctx.mergeSlice(side, f, slice, vMask, false);
            }
        }
    }

    private static boolean solidTranslucentExposed(
            int selfId, int selfMat, int selfColor, int nbCell, int nx, int ny, int nz,
            int[] flags, int[] dColor, int[] dTint, int[] dLayerOcc, String[] keys,
            int[] noise16, int[][] noise32, int[] materials, int n2,
            TileMesher.BinaryIdContext ctx, WindowTintResolver tintResolver) {
        int nbId = nbCell >>> 8, nbF = flags[nbId];
        if ((nbF & TerrainRebaker.IdBakeTable.SOLID) == 0 || (nbF & TerrainRebaker.IdBakeTable.PROXY) != 0) return true;
        int nbLo = dLayerOcc[nbId];
        if ((nbLo & 3) != 2) return true;
        long nbMt = resolveWindowMat(nbId, false, nx, ny, nz, nbF, keys, dTint,
                noise16, noise32, materials, n2, ctx, tintResolver);
        int nbMat = (int) (nbMt >>> 32);
        return selfMat != nbMat || (selfMat == 0 && (0xff000000 | selfColor) != (0xff000000 | dColor[nbId]));
    }

    private static void meshWindowFluid(
            int side, int[] window, int[] flags, int[] dLayerOcc,
            int[] fColor, int[] fTint, int[] fLayerOcc, int[] fLight, String[] fKeys, int[] fluidType,
            int[] noise16, int[][] noise32, int unknownLight, int singlePureFluidId, int domFluidId,
            int[] materials, int n2, TileMesher.BinaryIdContext ctx, WindowTintResolver tintResolver,
            BooleanSupplier cancelled) {
        ctx.beginFluid(side);
        final int W = side + 2, P = W * W;
        final boolean fluidSeams = TileMesher.fluidSeamsEnabled();
        final long[] fluidRows = ctx.fluidRows, domFluidRows = ctx.domFluidRows;
        final long[][] faces = ctx.faces;
        final int[] sm = ctx.faceSliceMask;

        if (singlePureFluidId >= 0 && fluidSeams) {
            final long[] occ0 = ctx.occ[0], occ1 = ctx.occ[1], occ2 = ctx.occ[2],
                    occ3 = ctx.occ[3], occ4 = ctx.occ[4], occ5 = ctx.occ[5];
            final long[] f0 = faces[0], f1 = faces[1], f2 = faces[2], f3 = faces[3], f4 = faces[4], f5 = faces[5];
            final long notLastX = ~(1L << (side - 1));
            final int ftSelf = fluidType[singlePureFluidId];
            int sm0 = 0, sm1 = 0, sm2 = 0, sm3 = 0, sm4 = 0, sm5 = 0;
            for (int y = 0; y < side; y++) {
                if ((y & 7) == 0 && cancelled != null && cancelled.getAsBoolean()) {
                    throw new java.util.concurrent.CancellationException("Obsolete terrain mesh");
                }
                int yRow = y * side, yPad = (y + 1) * W, yWin = (y + 1) * P + 1;
                long yBit = 1L << y;
                for (int z = 0; z < side; z++) {
                    long fl = fluidRows[yRow + z];
                    if (fl == 0L) continue;
                    int padRow = yPad + z + 1;
                    long v0 = (fl & ~1L) & ~(fl << 1) & ~occ1[padRow];
                    long v1 = (fl & notLastX) & ~(fl >>> 1) & ~(occ0[padRow] >>> 2);
                    long v2 = y == 0 ? 0L : fl & ~fluidRows[yRow - side + z] & ~(occ3[padRow - W] >>> 1);
                    long v3;
                    if (y == side - 1) {
                        v3 = 0L;
                        long top = fl;
                        int zWin = yWin + (z + 1) * W;
                        while (top != 0L) {
                            int x = Long.numberOfTrailingZeros(top); top &= top - 1;
                            int uc = window[zWin + x + P];
                            if (uc == UNKNOWN || (uc >>> 8) >= fluidType.length || fluidType[uc >>> 8] != ftSelf) {
                                v3 |= 1L << x;
                            }
                        }
                    } else {
                        v3 = fl & ~fluidRows[yRow + side + z] & ~(occ2[padRow + W] >>> 1);
                    }
                    long v4 = z == 0 ? 0L : fl & ~fluidRows[yRow + z - 1] & ~(occ5[padRow - 1] >>> 1);
                    long v5 = z == side - 1 ? 0L : fl & ~fluidRows[yRow + z + 1] & ~(occ4[padRow + 1] >>> 1);
                    while (v0 != 0L) { int x = Long.numberOfTrailingZeros(v0); v0 &= v0 - 1; f0[x * side + z] |= yBit; sm0 |= 1 << x; }
                    while (v1 != 0L) { int x = Long.numberOfTrailingZeros(v1); v1 &= v1 - 1; f1[x * side + z] |= yBit; sm1 |= 1 << x; }
                    long zBit = 1L << z;
                    if (v2 != 0L) {
                        sm2 |= 1 << y;
                        int yBase = y * side;
                        while (v2 != 0L) { int x = Long.numberOfTrailingZeros(v2); v2 &= v2 - 1; f2[yBase + x] |= zBit; }
                    }
                    if (v3 != 0L) {
                        sm3 |= 1 << y;
                        int yBase = y * side;
                        while (v3 != 0L) { int x = Long.numberOfTrailingZeros(v3); v3 &= v3 - 1; f3[yBase + x] |= zBit; }
                    }
                    if (v4 != 0L) { f4[z * side + y] |= v4; sm4 |= 1 << z; }
                    if (v5 != 0L) { f5[z * side + y] |= v5; sm5 |= 1 << z; }
                }
            }
            sm[0] = sm0; sm[1] = sm1; sm[2] = sm2; sm[3] = sm3; sm[4] = sm4; sm[5] = sm5;
        } else if (domFluidId >= 0 && fluidSeams) {
            final long[] occ0 = ctx.occ[0], occ1 = ctx.occ[1], occ2 = ctx.occ[2],
                    occ3 = ctx.occ[3], occ4 = ctx.occ[4], occ5 = ctx.occ[5];
            final long[] f0 = faces[0], f1 = faces[1], f2 = faces[2], f3 = faces[3], f4 = faces[4], f5 = faces[5];
            final long notLastX = ~(1L << (side - 1));
            final int domFlg = flags[domFluidId], ftDom = fluidType[domFluidId];
            final int domMatConst = (domFlg & TerrainRebaker.IdBakeTable.FLUID_TINTED) == 0
                    ? (int) (resolveWindowMat(domFluidId, true, 0, 0, 0, domFlg, fKeys, fTint,
                            noise16, noise32, materials, n2, ctx, tintResolver) >>> 32)
                    : -1;
            int sm0 = 0, sm1 = 0, sm2 = 0, sm3 = 0, sm4 = 0, sm5 = 0;
            for (int y = 0; y < side; y++) {
                if ((y & 7) == 0 && cancelled != null && cancelled.getAsBoolean()) {
                    throw new java.util.concurrent.CancellationException("Obsolete terrain mesh");
                }
                int yRow = y * side, yPad = (y + 1) * W, yWin = (y + 1) * P + 1;
                long yBit = 1L << y;
                for (int z = 0; z < side; z++) {
                    long fl = fluidRows[yRow + z];
                    if (fl == 0L) continue;
                    long dom = domFluidRows[yRow + z];
                    int zWin = yWin + (z + 1) * W;
                    if (dom != 0L) {
                        int padRow = yPad + z + 1;
                        long otherRow = fl & ~dom;
                        long v0 = (dom & ~1L) & ~(dom << 1) & ~occ1[padRow];
                        long v1 = (dom & notLastX) & ~(dom >>> 1) & ~(occ0[padRow] >>> 2);
                        long v2 = y == 0 ? 0L : dom & ~domFluidRows[yRow - side + z] & ~(occ3[padRow - W] >>> 1);
                        long v3;
                        if (y == side - 1) {
                            v3 = 0L;
                            long top = dom;
                            while (top != 0L) {
                                int x = Long.numberOfTrailingZeros(top); top &= top - 1;
                                int uc = window[zWin + x + P];
                                if (uc == UNKNOWN || (uc >>> 8) >= fluidType.length || fluidType[uc >>> 8] != ftDom) {
                                    v3 |= 1L << x;
                                }
                            }
                        } else {
                            v3 = dom & ~domFluidRows[yRow + side + z] & ~(occ2[padRow + W] >>> 1);
                        }
                        long v4 = z == 0 ? 0L : dom & ~domFluidRows[yRow + z - 1] & ~(occ5[padRow - 1] >>> 1);
                        long v5 = z == side - 1 ? 0L : dom & ~domFluidRows[yRow + z + 1] & ~(occ4[padRow + 1] >>> 1);

                        if (v0 != 0L) {
                            long nbOther = otherRow << 1;
                            long pure = v0 & ~nbOther;
                            long mixed = v0 & nbOther;
                            if (mixed != 0L) {
                                pure |= filterDomMixed(0, domFluidId, domFlg, domMatConst, mixed, -1,
                                        y, z, zWin, window, flags, fColor, fTint, fLayerOcc, fKeys,
                                        noise16, noise32, materials, n2, ctx, tintResolver);
                            }
                            while (pure != 0L) { int x = Long.numberOfTrailingZeros(pure); pure &= pure - 1; f0[x * side + z] |= yBit; sm0 |= 1 << x; }
                        }
                        if (v1 != 0L) {
                            long nbOther = otherRow >>> 1;
                            long pure = v1 & ~nbOther;
                            long mixed = v1 & nbOther;
                            if (mixed != 0L) {
                                pure |= filterDomMixed(1, domFluidId, domFlg, domMatConst, mixed, 1,
                                        y, z, zWin, window, flags, fColor, fTint, fLayerOcc, fKeys,
                                        noise16, noise32, materials, n2, ctx, tintResolver);
                            }
                            while (pure != 0L) { int x = Long.numberOfTrailingZeros(pure); pure &= pure - 1; f1[x * side + z] |= yBit; sm1 |= 1 << x; }
                        }
                        long zBit = 1L << z;
                        if (v2 != 0L) {
                            int nbRow = yRow - side + z;
                            long nbOther = fluidRows[nbRow] & ~domFluidRows[nbRow];
                            long pure = v2 & ~nbOther;
                            long mixed = v2 & nbOther;
                            if (mixed != 0L) {
                                pure |= filterDomMixed(2, domFluidId, domFlg, domMatConst, mixed, -P,
                                        y, z, zWin, window, flags, fColor, fTint, fLayerOcc, fKeys,
                                        noise16, noise32, materials, n2, ctx, tintResolver);
                            }
                            if (pure != 0L) {
                                sm2 |= 1 << y;
                                while (pure != 0L) { int x = Long.numberOfTrailingZeros(pure); pure &= pure - 1; f2[yRow + x] |= zBit; }
                            }
                        }
                        if (v3 != 0L) {
                            long nbOther = y == side - 1 ? 0L : (fluidRows[yRow + side + z] & ~domFluidRows[yRow + side + z]);
                            long pure = v3 & ~nbOther;
                            long mixed = v3 & nbOther;
                            if (mixed != 0L) {
                                pure |= filterDomMixed(3, domFluidId, domFlg, domMatConst, mixed, P,
                                        y, z, zWin, window, flags, fColor, fTint, fLayerOcc, fKeys,
                                        noise16, noise32, materials, n2, ctx, tintResolver);
                            }
                            if (pure != 0L) {
                                sm3 |= 1 << y;
                                while (pure != 0L) { int x = Long.numberOfTrailingZeros(pure); pure &= pure - 1; f3[yRow + x] |= zBit; }
                            }
                        }
                        if (v4 != 0L) {
                            int nbRow = yRow + z - 1;
                            long nbOther = fluidRows[nbRow] & ~domFluidRows[nbRow];
                            long pure = v4 & ~nbOther;
                            long mixed = v4 & nbOther;
                            if (mixed != 0L) {
                                pure |= filterDomMixed(4, domFluidId, domFlg, domMatConst, mixed, -W,
                                        y, z, zWin, window, flags, fColor, fTint, fLayerOcc, fKeys,
                                        noise16, noise32, materials, n2, ctx, tintResolver);
                            }
                            if (pure != 0L) { f4[z * side + y] |= pure; sm4 |= 1 << z; }
                        }
                        if (v5 != 0L) {
                            int nbRow = yRow + z + 1;
                            long nbOther = fluidRows[nbRow] & ~domFluidRows[nbRow];
                            long pure = v5 & ~nbOther;
                            long mixed = v5 & nbOther;
                            if (mixed != 0L) {
                                pure |= filterDomMixed(5, domFluidId, domFlg, domMatConst, mixed, W,
                                        y, z, zWin, window, flags, fColor, fTint, fLayerOcc, fKeys,
                                        noise16, noise32, materials, n2, ctx, tintResolver);
                            }
                            if (pure != 0L) { f5[z * side + y] |= pure; sm5 |= 1 << z; }
                        }
                    }
                    long other = fl & ~dom;
                    if (other != 0L) {
                        meshScalarFluidBits(other, y, z, zWin, side, W, P, true,
                                window, flags, dLayerOcc, fColor, fTint, fLayerOcc, fKeys, fluidType,
                                noise16, noise32, materials, n2, ctx, tintResolver, faces, sm);
                    }
                }
            }
            sm[0] |= sm0; sm[1] |= sm1; sm[2] |= sm2; sm[3] |= sm3; sm[4] |= sm4; sm[5] |= sm5;
        } else {
            for (int y = 0; y < side; y++) {
                if ((y & 7) == 0 && cancelled != null && cancelled.getAsBoolean()) {
                    throw new java.util.concurrent.CancellationException("Obsolete terrain mesh");
                }
                int yRow = y * side, yWin = (y + 1) * P + 1;
                for (int z = 0; z < side; z++) {
                    long fl = fluidRows[yRow + z];
                    if (fl == 0L) continue;
                    int zWin = yWin + (z + 1) * W;
                    meshScalarFluidBits(fl, y, z, zWin, side, W, P, fluidSeams,
                            window, flags, dLayerOcc, fColor, fTint, fLayerOcc, fKeys, fluidType,
                            noise16, noise32, materials, n2, ctx, tintResolver, faces, sm);
                }
            }
        }

        if ((sm[0] | sm[1] | sm[2] | sm[3] | sm[4] | sm[5]) == 0) return;
        final long[] sliceKeys = ctx.sliceKeys;
        final int[] sliceMetas = ctx.sliceMetas, sliceColors = ctx.sliceColors;
        if (singlePureFluidId >= 0) {
            int spId = singlePureFluidId;
            int spFlg = flags[spId];
            boolean spTinted = (spFlg & TerrainRebaker.IdBakeTable.FLUID_TINTED) != 0;
            int spUnshaded = fColor[spId];
            int spLayer = fLayerOcc[spId] & 3;
            int spLi = fLight[spId];
            boolean spExtLight = (spLi & 16) != 0;
            int spEmit = spLi & 15;
            int uniformMat = -1, uniformTint = 0;
            if (!spTinted) {
                long mt = resolveWindowMat(spId, true, 0, 0, 0, spFlg, fKeys, fTint,
                        noise16, noise32, materials, n2, ctx, tintResolver);
                uniformMat = (int) (mt >>> 32);
                uniformTint = (int) mt;
            } else {
                int uniformBiome = uniformWindowBiome(noise16, noise32);
                if (uniformBiome != Integer.MIN_VALUE) {
                    int slot = spId * 2 + 1;
                    if (materials[n2 + slot] != uniformBiome) {
                        var captured = tintResolver.resolve(spId, uniformBiome, true);
                        materials[n2 + slot] = uniformBiome;
                        materials[n2 * 2 + slot] = ctx.bindMaterial(captured.key());
                        materials[n2 * 3 + slot] = captured.tint();
                    }
                    uniformMat = materials[n2 * 2 + slot];
                    uniformTint = materials[n2 * 3 + slot];
                }
            }
            if (uniformMat >= 0) {
                for (int f = 0; f < 6; f++) {
                    int activeSlices = sm[f];
                    if (activeSlices == 0 || ctx.isEmptyFace(uniformMat, f)) continue;
                    if (cancelled != null && cancelled.getAsBoolean()) {
                        throw new java.util.concurrent.CancellationException("Obsolete terrain mesh");
                    }
                    int stepOff = stepOffset(f, W, P);
                    int axis = f >>> 1;
                    int atStep = axis == 0 ? P : (axis == 1 ? W : 1);
                    int metaBase = uniformMat | (f << 24) | (spLayer << 27);
                    int faceColor = uniformMat == 0 ? TileMesher.shadeFaceColor(spUnshaded, f) : uniformTint;
                    long[] rows = faces[f];
                    while (activeSlices != 0) {
                        int slice = Integer.numberOfTrailingZeros(activeSlices); activeSlices &= activeSlices - 1;
                        int rowBase = slice * side, vMask = 0;
                        for (int v = 0; v < side; v++) {
                            long bits = rows[rowBase + v];
                            if (bits == 0L) continue;
                            vMask |= 1 << v;
                            int vOff = v * side;
                            int atBase = axis == 0 ? (P + (v + 1) * W + slice + 1)
                                    : (axis == 1 ? ((slice + 1) * P + W + v + 1) : ((v + 1) * P + (slice + 1) * W + 1));
                            while (bits != 0L) {
                                int u = Long.numberOfTrailingZeros(bits); bits &= bits - 1;
                                int at = atBase + u * atStep;
                                int raw = spExtLight ? lightOf(window[at + stepOff], unknownLight) : (window[at] & 255);
                                int faceLight = (raw & 240) | Math.max(spEmit, raw & 15);
                                int idx = vOff + u;
                                sliceKeys[idx] = TileMesher.binarySurfaceKey(uniformMat, spUnshaded, uniformTint, spLayer, faceLight);
                                sliceMetas[idx] = metaBase | (faceLight << 16);
                                sliceColors[idx] = faceColor;
                            }
                        }
                        if (vMask != 0) ctx.mergeSlice(side, f, slice, vMask, false);
                    }
                }
                return;
            }
        }
        for (int f = 0; f < 6; f++) {
            int activeSlices = sm[f];
            if (activeSlices == 0) continue;
            if (cancelled != null && cancelled.getAsBoolean()) {
                throw new java.util.concurrent.CancellationException("Obsolete terrain mesh");
            }
            int stepOff = stepOffset(f, W, P);
            int axis = f >>> 1;
            int atStep = axis == 0 ? P : (axis == 1 ? W : 1);
            long[] rows = faces[f];
            while (activeSlices != 0) {
                int slice = Integer.numberOfTrailingZeros(activeSlices); activeSlices &= activeSlices - 1;
                int rowBase = slice * side, vMask = 0;
                for (int v = 0; v < side; v++) {
                    long bits = rows[rowBase + v];
                    if (bits == 0L) continue;
                    int vOff = v * side;
                    int atBase = axis == 0 ? (P + (v + 1) * W + slice + 1)
                            : (axis == 1 ? ((slice + 1) * P + W + v + 1) : ((v + 1) * P + (slice + 1) * W + 1));
                    long kept = bits;
                    while (bits != 0L) {
                        int u = Long.numberOfTrailingZeros(bits); bits &= bits - 1;
                        int x = axis == 0 ? slice : (axis == 1 ? v : u);
                        int y = axis == 0 ? u : (axis == 1 ? slice : v);
                        int z = axis == 0 ? v : (axis == 1 ? u : slice);
                        int at = atBase + u * atStep;
                        int cell = window[at], id = cell >>> 8, flg = flags[id];
                        long mt = resolveWindowMat(id, true, x, y, z, flg, fKeys, fTint,
                                noise16, noise32, materials, n2, ctx, tintResolver);
                        int mat = (int) (mt >>> 32), tint = (int) mt;
                        if (ctx.isEmptyFace(mat, f)) {
                            kept &= ~(1L << u);
                            continue;
                        }
                        int unshaded = fColor[id], layer = fLayerOcc[id] & 3;
                        int li = fLight[id];
                        int raw = (li & 16) != 0 ? lightOf(window[at + stepOff], unknownLight) : (cell & 255);
                        int faceLight = (raw & 240) | Math.max(li & 15, raw & 15);
                        int idx = vOff + u;
                        sliceKeys[idx] = TileMesher.binarySurfaceKey(mat, unshaded, tint, layer, faceLight);
                        sliceMetas[idx] = mat | (faceLight << 16) | (f << 24) | (layer << 27);
                        sliceColors[idx] = mat == 0 ? TileMesher.shadeFaceColor(unshaded, f) : tint;
                    }
                    rows[rowBase + v] = kept;
                    if (kept != 0L) vMask |= 1 << v;
                }
                if (vMask != 0) ctx.mergeSlice(side, f, slice, vMask, false);
            }
        }
    }

    private static long filterDomMixed(
            int f, int domFluidId, int domFlg, int domMatConst, long mixed, int stepOff,
            int y, int z, int zWin, int[] window, int[] flags, int[] fColor, int[] fTint, int[] fLayerOcc, String[] fKeys,
            int[] noise16, int[][] noise32, int[] materials, int n2,
            TileMesher.BinaryIdContext ctx, WindowTintResolver tintResolver) {
        long keep = 0L;
        int sx = stepX(f), sy = stepY(f), sz = stepZ(f), oppBit = 1 << (f ^ 1);
        while (mixed != 0L) {
            int x = Long.numberOfTrailingZeros(mixed);
            mixed &= mixed - 1;
            int nbId = window[zWin + x + stepOff] >>> 8;
            int nbLo = fLayerOcc[nbId];
            if (((nbLo >>> 8) & oppBit) != 0) continue;
            if ((nbLo & 3) == 2) {
                int domMat = domMatConst >= 0 ? domMatConst
                        : (int) (resolveWindowMat(domFluidId, true, x, y, z, domFlg, fKeys, fTint,
                                noise16, noise32, materials, n2, ctx, tintResolver) >>> 32);
                if (ctx.isEmptyFace(domMat, f)) continue;
                long nbMt = resolveWindowMat(nbId, true, x + sx, y + sy, z + sz, flags[nbId], fKeys, fTint,
                        noise16, noise32, materials, n2, ctx, tintResolver);
                int nbMat = (int) (nbMt >>> 32);
                if (domMat == nbMat && (domMat != 0 || (0xff000000 | fColor[domFluidId]) == (0xff000000 | fColor[nbId]))) {
                    continue;
                }
            }
            keep |= 1L << x;
        }
        return keep;
    }

    private static void meshScalarFluidBits(
            long fl, int y, int z, int zWin, int side, int W, int P, boolean fluidSeams,
            int[] window, int[] flags, int[] dLayerOcc, int[] fColor, int[] fTint, int[] fLayerOcc,
            String[] fKeys, int[] fluidType, int[] noise16, int[][] noise32, int[] materials, int n2,
            TileMesher.BinaryIdContext ctx, WindowTintResolver tintResolver, long[][] faces, int[] sm) {
        while (fl != 0L) {
            int x = Long.numberOfTrailingZeros(fl);
            fl &= fl - 1;
            int at = zWin + x, cell = window[at], id = cell >>> 8, flg = flags[id];
            int solidOcc = (flg & TerrainRebaker.IdBakeTable.SOLID) != 0 && (flg & TerrainRebaker.IdBakeTable.PROXY) == 0
                    ? (dLayerOcc[id] >>> 8) & 63 : 0;
            if (solidOcc == 63) continue;
            int mat = -1;
            int selfLayer = fLayerOcc[id] & 3;
            for (int f = 0; f < 6; f++) {
                if ((solidOcc & (1 << f)) != 0) continue;
                int stepOff = stepOffset(f, W, P);
                int nx = x + stepX(f), ny = y + stepY(f), nz = z + stepZ(f);
                int nbId = -1, nbF = 0, nbLo = 0;
                if ((nx | ny | nz) < 0 || nx >= side || ny >= side || nz >= side) {
                    if (fluidSeams) {
                        if (f != 3) continue;
                        int uc = window[at + P];
                        if (uc != UNKNOWN && (uc >>> 8) < fluidType.length && fluidType[uc >>> 8] == fluidType[id]) {
                            continue;
                        }
                    }
                } else {
                    int nb = window[at + stepOff];
                    if (nb != UNKNOWN) {
                        nbId = nb >>> 8;
                        if (nbId == id && (((fLayerOcc[id] >>> 8) & (1 << (f ^ 1))) != 0 || selfLayer == 2)) continue;
                        nbF = flags[nbId];
                        if ((nbF & TerrainRebaker.IdBakeTable.SOLID) != 0 && (nbF & TerrainRebaker.IdBakeTable.PROXY) == 0
                                && (((dLayerOcc[nbId] >>> 8) & (1 << (f ^ 1))) != 0)) continue;
                        if ((nbF & TerrainRebaker.IdBakeTable.FLUID) != 0) {
                            nbLo = fLayerOcc[nbId];
                            if (((nbLo >>> 8) & (1 << (f ^ 1))) != 0) continue;
                        }
                    }
                }
                if (mat < 0) {
                    long selfMt = resolveWindowMat(id, true, x, y, z, flg, fKeys, fTint,
                            noise16, noise32, materials, n2, ctx, tintResolver);
                    mat = (int) (selfMt >>> 32);
                }
                if (ctx.isEmptyFace(mat, f)) continue;
                if (nbId >= 0 && (nbF & TerrainRebaker.IdBakeTable.FLUID) != 0 && selfLayer == 2 && (nbLo & 3) == 2) {
                    long nbMt = resolveWindowMat(nbId, true, nx, ny, nz, nbF, fKeys, fTint,
                            noise16, noise32, materials, n2, ctx, tintResolver);
                    int nbMat = (int) (nbMt >>> 32);
                    if (mat == nbMat && (mat != 0 || (0xff000000 | fColor[id]) == (0xff000000 | fColor[nbId]))) {
                        continue;
                    }
                }
                int slice = f / 2 == 0 ? x : (f / 2 == 1 ? y : z);
                int u = f / 2 == 0 ? y : (f / 2 == 1 ? z : x);
                int v = f / 2 == 0 ? z : (f / 2 == 1 ? x : y);
                faces[f][slice * side + v] |= 1L << u;
                sm[f] |= 1 << slice;
            }
        }
    }

    private static long resolveWindowMat(
            int id, boolean fluid, int x, int y, int z, int flg, String[] keys, int[] tintTable,
            int[] noise16, int[][] noise32, int[] materials, int n2,
            TileMesher.BinaryIdContext ctx, WindowTintResolver tintResolver) {
        int tintedBit = fluid ? TerrainRebaker.IdBakeTable.FLUID_TINTED : TerrainRebaker.IdBakeTable.SOLID_TINTED;
        int slot = id * 2 + (fluid ? 1 : 0);
        if ((flg & tintedBit) != 0) {
            int biome = windowBiomeAt(noise16, noise32, x, y, z);
            if (materials[n2 + slot] != biome) {
                var captured = tintResolver.resolve(id, biome, fluid);
                materials[n2 + slot] = biome;
                materials[n2 * 2 + slot] = ctx.bindMaterial(captured.key());
                materials[n2 * 3 + slot] = captured.tint();
            }
            return Integer.toUnsignedLong(materials[n2 * 2 + slot]) << 32 | Integer.toUnsignedLong(materials[n2 * 3 + slot]);
        }
        int m = materials[slot];
        if (m < 0) materials[slot] = m = ctx.bindMaterial(keys[id]);
        return (Integer.toUnsignedLong(m) << 32) | Integer.toUnsignedLong(tintTable[id]);
    }

    private static int uniformWindowBiome(int[] noise16, int[][] noise32) {
        if (noise32 == null) {
            return noise16 != null && noise16.length == 1 ? noise16[0] : Integer.MIN_VALUE;
        }
        int first = Integer.MIN_VALUE;
        for (int o = 0; o < 8; o++) {
            int[] n = noise32[o];
            if (n == null) continue;
            if (n.length != 1) return Integer.MIN_VALUE;
            int b = n[0];
            if (first == Integer.MIN_VALUE) first = b;
            else if (b != first) return Integer.MIN_VALUE;
        }
        return first;
    }

    private static int windowBiomeAt(int[] noise16, int[][] noise32, int x, int y, int z) {
        int[] n;
        if (noise32 != null) {
            int o = ((x >>> 4) & 1) | (((y >>> 4) & 1) << 1) | (((z >>> 4) & 1) << 2);
            n = noise32[o];
        } else {
            n = noise16;
        }
        if (n == null) return -1;
        return n.length == 1 ? n[0] : n[((x & 15) >>> 2) + ((z & 15) >>> 2) * 4 + ((y & 15) >>> 2) * 16];
    }

    static TerrainRebaker.CoarseMeshResult meshCoarse(
            LodNodeKey key,
            int[] solidCells, IdNode[] solidAround,
            int[] fluidCells, IdNode[] fluidAround, byte[] fluidDrops,
            TerrainRebaker.IdBakeTable.View v,
            TerrainRebaker.IdBiomes biomes,
            int cellSize, int originX, int originY, int originZ,
            WindowTintResolver tintResolver, BooleanSupplier cancelled) {
        int[] flags = v.flags();
        int n = flags.length;
        var ts = SCRATCH.get();
        var ctx = ts.ctx;
        ctx.reset(16, cellSize, true);
        int[] state = ts.materials;
        if (state.length < n * 14) {
            state = new int[n * 14];
            ts.materials = state;
        }
        int s2 = n * 7;
        Arrays.fill(state, 0, n, -1);
        Arrays.fill(state, n, 2 * n, Integer.MIN_VALUE);
        Arrays.fill(state, 4 * n, 5 * n, Integer.MIN_VALUE);
        Arrays.fill(state, s2, s2 + n, -1);
        Arrays.fill(state, s2 + n, s2 + 2 * n, Integer.MIN_VALUE);
        Arrays.fill(state, s2 + 4 * n, s2 + 5 * n, Integer.MIN_VALUE);

        int singleBiome = TerrainRebaker.ID_FAST_SINGLE_TINT && biomes != null
                ? biomes.quartBiomeId(originX + cellSize * 8, originY + cellSize * 8, originZ + cellSize * 8)
                : Integer.MIN_VALUE;

        boolean exposed = false;
        int tintedCount = 0, missingCount = 0;

        if (solidCells != null) {
            int res = processCoarseSolid(key, solidCells, solidAround, flags, v.color(), v.tint(), v.layerOcc(), v.key(),
                    biomes, singleBiome, cellSize, originX, originY, originZ, state, n, ctx, tintResolver, cancelled);
            if (res == -1) return null;
            exposed |= (res & 1) != 0;
            tintedCount += res >>> 16;
            missingCount += (res >>> 1) & 0x7fff;
        }
        if (fluidCells != null) {
            ctx.beginFluid(16);
            int res = processCoarseFluid(key, solidCells, solidAround, fluidCells, fluidAround, fluidDrops,
                    flags, v.color(), v.layerOcc(), v.fColor(), v.fTint(), v.fLayerOcc(), v.fKey(),
                    biomes, singleBiome, cellSize, originX, originY, originZ, state, s2, n,
                    ts.matPerCell, ts.tintPerCell, ctx, tintResolver, cancelled);
            if (res == -1) return null;
            exposed |= (res & 1) != 0;
            tintedCount += res >>> 16;
            missingCount += (res >>> 1) & 0x7fff;
        }
        if (tintedCount > 0) TerrainRebaker.ID_COARSE_TINTED.add(tintedCount);
        if (missingCount > 0) TerrainRebaker.ID_COARSE_MISSING.add(missingCount);
        var mesh = ctx.finish(fluidCells != null);
        return new TerrainRebaker.CoarseMeshResult(mesh, exposed ? 1.733f * (cellSize - 1) : 0f, false);
    }

    private static int processCoarseSolid(
            LodNodeKey key, int[] cells, IdNode[] around, int[] flags, int[] color, int[] tint, int[] layerOcc, String[] keys,
            TerrainRebaker.IdBiomes biomes, int singleBiome, int cellSize, int originX, int originY, int originZ,
            int[] state, int n, TileMesher.BinaryIdContext ctx, WindowTintResolver tintResolver, BooleanSupplier cancelled) {
        final int W = 18;
        final long[] present = ctx.present, emptyAdj = ctx.emptyNeighbors;
        final long[] occ0 = ctx.occ[0], occ1 = ctx.occ[1], occ2 = ctx.occ[2],
                occ3 = ctx.occ[3], occ4 = ctx.occ[4], occ5 = ctx.occ[5];
        int missingCount = 0, tintedCount = 0;
        boolean hasTranslucentSolid = false, anySolid = false;

        final int FLAG_FULL_OPAQUE = TerrainRebaker.IdBakeTable.FULL_OPAQUE;
        for (int y = 0; y < 16; y++) {
            if ((y & 7) == 0 && cancelled != null && cancelled.getAsBoolean()) return -1;
            int yGrid = y << 8, yPad = (y + 1) * W;
            for (int z = 0; z < 16; z++) {
                int zGrid = yGrid | (z << 4), padRow = yPad + z + 1;
                long pRow = 0L, eRow = 0L, fullRow = 0L, r0 = 0L, r1 = 0L, r2 = 0L, r3 = 0L, r4 = 0L, r5 = 0L;
                for (int x = 0; x < 16; x++) {
                    int val = cells[zGrid | x];
                    if (val == UNKNOWN) continue;
                    int id = val >>> 8;
                    if (id == EMPTY) {
                        eRow |= 1L << (x + 1);
                        continue;
                    }
                    int f = flags[id];
                    if ((f & FLAG_FULL_OPAQUE) != 0) {
                        long bit = 1L << (x + 1);
                        pRow |= bit;
                        fullRow |= bit;
                        continue;
                    }
                    boolean proxy = (f & TerrainRebaker.IdBakeTable.PROXY) != 0;
                    if (!proxy && (f & TerrainRebaker.IdBakeTable.SOLID) == 0) {
                        missingCount++;
                        continue;
                    }
                    long bit = 1L << (x + 1);
                    pRow |= bit;
                    if (!proxy) {
                        int lo = layerOcc[id];
                        if ((lo & 3) == 2) hasTranslucentSolid = true;
                        int o = (lo >>> 8) & 63;
                        if (o == 63) {
                            fullRow |= bit;
                        } else if (o != 0) {
                            if ((o & 1) != 0) r0 |= bit;
                            if ((o & 2) != 0) r1 |= bit;
                            if ((o & 4) != 0) r2 |= bit;
                            if ((o & 8) != 0) r3 |= bit;
                            if ((o & 16) != 0) r4 |= bit;
                            if ((o & 32) != 0) r5 |= bit;
                        }
                    }
                }
                if (pRow != 0L) { present[padRow] = pRow; anySolid = true; }
                if (eRow != 0L) emptyAdj[padRow] = eRow;
                if (fullRow != 0L || (r0 | r1 | r2 | r3 | r4 | r5) != 0L) {
                    occ0[padRow] = fullRow | r0;
                    occ1[padRow] = fullRow | r1;
                    occ2[padRow] = fullRow | r2;
                    occ3[padRow] = fullRow | r3;
                    occ4[padRow] = fullRow | r4;
                    occ5[padRow] = fullRow | r5;
                }
            }
        }
        if (!anySolid) return (missingCount << 1);

        boolean exposed = hasAirNeighbor(present, emptyAdj, around);
        extractVisibleSolidFaces(16, ctx, present, occ0, occ1, occ2, occ3, occ4, occ5);

        final long[] sliceKeys = ctx.sliceKeys;
        final int[] sliceMetas = ctx.sliceMetas, sliceColors = ctx.sliceColors;
        int lastQx = Integer.MIN_VALUE, lastQy = Integer.MIN_VALUE, lastQz = Integer.MIN_VALUE, lastBiome = Integer.MIN_VALUE;
        int halfCell = cellSize >> 1;

        for (int f = 0; f < 6; f++) {
            int sm = ctx.faceSliceMask[f];
            if (sm == 0) continue;
            if (cancelled != null && cancelled.getAsBoolean()) return -1;
            int axis = f >>> 1, cStep = coarseStep(f);
            int sx = stepX(f), sy = stepY(f), sz = stepZ(f);
            int iStep = axis == 0 ? 256 : (axis == 1 ? 16 : 1);
            long[] rows = ctx.faces[f];
            IdNode aroundFace = around != null ? around[f] : null;
            boolean aroundUniform = aroundFace == null || aroundFace.uniformValue();
            int aroundUniformVal = aroundFace == null ? UNKNOWN : (aroundUniform ? aroundFace.uniformCell() : 0);
            while (sm != 0) {
                int slice = Integer.numberOfTrailingZeros(sm); sm &= sm - 1;
                int rowBase = slice * 16, vMask = 0;
                boolean boundary = (f & 1) == 0 ? slice == 0 : slice == 15;
                for (int v = 0; v < 16; v++) {
                    long bits = rows[rowBase + v];
                    if (bits == 0L) continue;
                    int vOff = v * 16;
                    int iBase = axis == 0 ? (slice | (v << 4)) : (axis == 1 ? (v | (slice << 8)) : ((slice << 4) | (v << 8)));
                    long kept = bits;
                    while (bits != 0L) {
                        int u = Long.numberOfTrailingZeros(bits); bits &= bits - 1;
                        int x = axis == 0 ? slice : (axis == 1 ? v : u);
                        int y = axis == 0 ? u : (axis == 1 ? slice : v);
                        int z = axis == 0 ? v : (axis == 1 ? u : slice);
                        int i = iBase + u * iStep;
                        int val = cells[i], id = val >>> 8, flg = flags[id], own = val & 255;
                        int mat, tn, layer, unshaded;
                        if ((flg & TerrainRebaker.IdBakeTable.PROXY) != 0) {
                            mat = 0; tn = -1; layer = 0; unshaded = color[id];
                        } else {
                            int lo = layerOcc[id];
                            layer = lo & 3;
                            unshaded = color[id];
                            if ((flg & TerrainRebaker.IdBakeTable.SOLID_TINTED) != 0) {
                                int biome;
                                if (TerrainRebaker.ID_FAST_SINGLE_TINT && singleBiome != Integer.MIN_VALUE) {
                                    biome = singleBiome;
                                } else {
                                    int bx = originX + x * cellSize + halfCell, by = originY + y * cellSize + halfCell, bz = originZ + z * cellSize + halfCell;
                                    int qx = bx >> 2, qy = by >> 2, qz = bz >> 2;
                                    if (qx == lastQx && qy == lastQy && qz == lastQz) biome = lastBiome;
                                    else {
                                        biome = biomes == null ? Integer.MIN_VALUE : biomes.quartBiomeId(bx, by, bz);
                                        if (biome == Integer.MIN_VALUE) {
                                            if (tintedCount > 0) TerrainRebaker.ID_COARSE_TINTED.add(tintedCount);
                                            if (missingCount > 0) TerrainRebaker.ID_COARSE_MISSING.add(missingCount);
                                            return -1;
                                        }
                                        lastQx = qx; lastQy = qy; lastQz = qz; lastBiome = biome;
                                    }
                                }
                                long mt = lookupCoarseTinted(id, biome, false, state, 0, n, ctx, tintResolver);
                                mat = (int) (mt >>> 32); tn = (int) mt;
                                tintedCount++;
                            } else {
                                mat = state[id];
                                if (mat < 0) state[id] = mat = ctx.bindMaterial(keys[id]);
                                tn = tint[id];
                            }
                            if (hasTranslucentSolid && layer == 2 && !boundary) {
                                int nbVal = cells[i + cStep];
                                if (nbVal != UNKNOWN && (nbVal >>> 8) != EMPTY) {
                                    int nbId = nbVal >>> 8, nbF = flags[nbId];
                                    if ((nbF & TerrainRebaker.IdBakeTable.SOLID) != 0 && (nbF & TerrainRebaker.IdBakeTable.PROXY) == 0 && (layerOcc[nbId] & 3) == 2) {
                                        int nbMat;
                                        if ((nbF & TerrainRebaker.IdBakeTable.SOLID_TINTED) != 0) {
                                            int nbx = originX + (x + sx) * cellSize + halfCell, nby = originY + (y + sy) * cellSize + halfCell, nbz = originZ + (z + sz) * cellSize + halfCell;
                                            int nbBiome = biomes == null ? Integer.MIN_VALUE : (TerrainRebaker.ID_FAST_SINGLE_TINT && singleBiome != Integer.MIN_VALUE ? singleBiome : biomes.quartBiomeId(nbx, nby, nbz));
                                            if (nbBiome == Integer.MIN_VALUE) return -1;
                                            nbMat = (int) (lookupCoarseTinted(nbId, nbBiome, false, state, 0, n, ctx, tintResolver) >>> 32);
                                        } else {
                                            nbMat = state[nbId];
                                            if (nbMat < 0) state[nbId] = nbMat = ctx.bindMaterial(keys[nbId]);
                                        }
                                        if (mat == nbMat && (mat != 0 || (0xff000000 | unshaded) == (0xff000000 | color[nbId]))) {
                                            kept &= ~(1L << u);
                                            continue;
                                        }
                                    }
                                }
                            }
                            if (ctx.isEmptyFace(mat, f)) {
                                kept &= ~(1L << u);
                                continue;
                            }
                        }
                        int nbVal = boundary
                                ? (aroundUniform ? aroundUniformVal : aroundFace.cell(((x + sx) & 15) | (((z + sz) & 15) << 4) | (((y + sy) & 15) << 8)))
                                : cells[i + cStep];
                        int fl = TerrainRebaker.faceLightByte(own, nbVal);
                        int idx = vOff + u;
                        sliceKeys[idx] = TileMesher.binarySurfaceKey(mat, unshaded, tn, layer, fl);
                        sliceMetas[idx] = mat | (fl << 16) | (f << 24) | (layer << 27);
                        sliceColors[idx] = mat == 0 ? TileMesher.shadeFaceColor(unshaded, f) : tn;
                    }
                    rows[rowBase + v] = kept;
                    if (kept != 0L) vMask |= 1 << v;
                }
                if (vMask != 0) ctx.mergeSlice(16, f, slice, vMask, false);
            }
        }
        return (exposed ? 1 : 0) | ((missingCount & 0x7fff) << 1) | (tintedCount << 16);
    }

    private static int processCoarseFluid(
            LodNodeKey key, int[] solidCells, IdNode[] solidAround, int[] fluidCells, IdNode[] fluidAround, byte[] fluidDrops,
            int[] flags, int[] sColor, int[] sLayerOcc, int[] fColor, int[] fTint, int[] fLayerOcc, String[] fKeys,
            TerrainRebaker.IdBiomes biomes, int singleBiome, int cellSize, int originX, int originY, int originZ,
            int[] state, int sOff, int n, int[] matPerCell, int[] tintPerCell,
            TileMesher.BinaryIdContext ctx, WindowTintResolver tintResolver, BooleanSupplier cancelled) {
        final int W = 18;
        final long[] present = ctx.present, emptyAdj = ctx.emptyNeighbors, fluidRows = ctx.fluidRows;
        Arrays.fill(present, 0, 18 * 18, 0L);
        Arrays.fill(emptyAdj, 0, 18 * 18, 0L);
        int missingCount = 0, tintedCount = 0;
        boolean anyFluid = false;
        for (int y = 0; y < 16; y++) {
            if ((y & 7) == 0 && cancelled != null && cancelled.getAsBoolean()) return -1;
            int yGrid = y << 8, yPad = (y + 1) * W;
            for (int z = 0; z < 16; z++) {
                int zGrid = yGrid | (z << 4), padRow = yPad + z + 1;
                long pRow = 0L, eRow = 0L, flRow = 0L;
                for (int x = 0; x < 16; x++) {
                    int val = fluidCells[zGrid | x];
                    if (val == UNKNOWN) continue;
                    int id = val >>> 8;
                    if (id == EMPTY) { eRow |= 1L << (x + 1); continue; }
                    int f = flags[id];
                    if ((f & TerrainRebaker.IdBakeTable.FLUID) == 0) { missingCount++; continue; }
                    pRow |= 1L << (x + 1);
                    flRow |= 1L << x;
                    anyFluid = true;
                }
                if (pRow != 0L) present[padRow] = pRow;
                if (eRow != 0L) emptyAdj[padRow] = eRow;
                fluidRows[y * 16 + z] = flRow;
            }
        }
        if (!anyFluid) return (missingCount << 1);

        boolean exposed = hasAirNeighbor(present, emptyAdj, fluidAround);
        int lastQx = Integer.MIN_VALUE, lastQy = Integer.MIN_VALUE, lastQz = Integer.MIN_VALUE, lastBiome = Integer.MIN_VALUE;
        int halfCell = cellSize >> 1;
        final long[][] faces = ctx.faces;
        final int[] sm = ctx.faceSliceMask;
        final boolean fluidSeams = TileMesher.fluidSeamsEnabled();
        final IdNode aboveFluid = fluidAround != null ? fluidAround[3] : null;

        for (int y = 0; y < 16; y++) {
            if ((y & 7) == 0 && cancelled != null && cancelled.getAsBoolean()) return -1;
            int yRow = y * 16;
            for (int z = 0; z < 16; z++) {
                long fl = fluidRows[yRow + z];
                if (fl == 0L) continue;
                while (fl != 0L) {
                    int x = Long.numberOfTrailingZeros(fl); fl &= fl - 1;
                    int i = x | (z << 4) | (y << 8), val = fluidCells[i], id = val >>> 8, flg = flags[id];
                    int ownSolidOcc = 0;
                    if (solidCells != null) {
                        int sv = solidCells[i];
                        if (sv != UNKNOWN && (sv >>> 8) != EMPTY) {
                            int sid = sv >>> 8, sf = flags[sid];
                            if ((sf & TerrainRebaker.IdBakeTable.SOLID) != 0 && (sf & TerrainRebaker.IdBakeTable.PROXY) == 0) {
                                ownSolidOcc = (sLayerOcc[sid] >>> 8) & 63;
                                if (ownSolidOcc == 63) continue;
                            }
                        }
                    }
                    int mat = -1, tn = 0;
                    int selfLayer = fLayerOcc[id] & 3;
                    for (int f = 0; f < 6; f++) {
                        if ((ownSolidOcc & (1 << f)) != 0) continue;
                        int nx = x + stepX(f), ny = y + stepY(f), nz = z + stepZ(f);
                        int ofid = -1, off = 0, olo = 0;
                        if ((nx | ny | nz) < 0 || nx >= 16 || ny >= 16 || nz >= 16) {
                            if (fluidSeams) {
                                if (f != 3) continue;
                                if ((fluidDrops == null || fluidDrops[i] == 0) && aboveFluid != null && (aboveFluid.cell(i & 255) >>> 8) == id) {
                                    continue;
                                }
                            }
                        } else {
                            int other = i + coarseStep(f);
                            int ofv = fluidCells[other];
                            if (ofv != UNKNOWN && (ofv >>> 8) != EMPTY) {
                                ofid = ofv >>> 8;
                                if (ofid == id && (((fLayerOcc[id] >>> 8) & (1 << (f ^ 1))) != 0 || selfLayer == 2)) continue;
                                off = flags[ofid];
                                if ((off & TerrainRebaker.IdBakeTable.FLUID) != 0) {
                                    olo = fLayerOcc[ofid];
                                    if (((olo >>> 8) & (1 << (f ^ 1))) != 0) continue;
                                }
                            }
                            if (solidCells != null) {
                                int osv = solidCells[other];
                                if (osv != UNKNOWN && (osv >>> 8) != EMPTY) {
                                    int osid = osv >>> 8, osf = flags[osid];
                                    if ((osf & TerrainRebaker.IdBakeTable.SOLID) != 0 && (osf & TerrainRebaker.IdBakeTable.PROXY) == 0
                                            && (((sLayerOcc[osid] >>> 8) & (1 << (f ^ 1))) != 0)) continue;
                                }
                            }
                        }
                        if (mat < 0) {
                            if ((flg & TerrainRebaker.IdBakeTable.FLUID_TINTED) != 0) {
                                int biome;
                                if (TerrainRebaker.ID_FAST_SINGLE_TINT && singleBiome != Integer.MIN_VALUE) biome = singleBiome;
                                else {
                                    int bx = originX + x * cellSize + halfCell, by = originY + y * cellSize + halfCell, bz = originZ + z * cellSize + halfCell;
                                    int qx = bx >> 2, qy = by >> 2, qz = bz >> 2;
                                    if (qx == lastQx && qy == lastQy && qz == lastQz) biome = lastBiome;
                                    else {
                                        biome = biomes == null ? Integer.MIN_VALUE : biomes.quartBiomeId(bx, by, bz);
                                        if (biome == Integer.MIN_VALUE) return -1;
                                        lastQx = qx; lastQy = qy; lastQz = qz; lastBiome = biome;
                                    }
                                }
                                long mt = lookupCoarseTinted(id, biome, true, state, sOff, n, ctx, tintResolver);
                                mat = (int) (mt >>> 32); tn = (int) mt;
                                tintedCount++;
                            } else {
                                mat = state[sOff + id];
                                if (mat < 0) state[sOff + id] = mat = ctx.bindMaterial(fKeys[id]);
                                tn = fTint[id];
                            }
                            matPerCell[i] = mat; tintPerCell[i] = tn;
                        }
                        if (ctx.isEmptyFace(mat, f)) continue;
                        if (ofid >= 0 && (off & TerrainRebaker.IdBakeTable.FLUID) != 0 && selfLayer == 2 && (olo & 3) == 2) {
                            int oMat;
                            if ((off & TerrainRebaker.IdBakeTable.FLUID_TINTED) != 0) {
                                int nbx = originX + nx * cellSize + halfCell, nby = originY + ny * cellSize + halfCell, nbz = originZ + nz * cellSize + halfCell;
                                int nbBiome = biomes == null ? Integer.MIN_VALUE : (TerrainRebaker.ID_FAST_SINGLE_TINT && singleBiome != Integer.MIN_VALUE ? singleBiome : biomes.quartBiomeId(nbx, nby, nbz));
                                if (nbBiome == Integer.MIN_VALUE) return -1;
                                oMat = (int) (lookupCoarseTinted(ofid, nbBiome, true, state, sOff, n, ctx, tintResolver) >>> 32);
                            } else {
                                oMat = state[sOff + ofid];
                                if (oMat < 0) state[sOff + ofid] = oMat = ctx.bindMaterial(fKeys[ofid]);
                            }
                            if (mat == oMat && (mat != 0 || (0xff000000 | fColor[id]) == (0xff000000 | fColor[ofid]))) continue;
                        }
                        int slice = f / 2 == 0 ? x : (f / 2 == 1 ? y : z);
                        int u = f / 2 == 0 ? y : (f / 2 == 1 ? z : x);
                        int v = f / 2 == 0 ? z : (f / 2 == 1 ? x : y);
                        faces[f][slice * 16 + v] |= 1L << u;
                        sm[f] |= 1 << slice;
                    }
                }
            }
        }

        final long[] sliceKeys = ctx.sliceKeys;
        final int[] sliceMetas = ctx.sliceMetas, sliceColors = ctx.sliceColors, sliceDropKeys = ctx.sliceDropKeys;
        boolean hasDrops = fluidDrops != null;
        for (int f = 0; f < 6; f++) {
            int activeSlices = sm[f];
            if (activeSlices == 0) continue;
            if (cancelled != null && cancelled.getAsBoolean()) return -1;
            int axis = f >>> 1, cStep = coarseStep(f);
            int sx = stepX(f), sy = stepY(f), sz = stepZ(f);
            int iStep = axis == 0 ? 256 : (axis == 1 ? 16 : 1);
            long[] rows = faces[f];
            IdNode aroundFace = fluidAround != null ? fluidAround[f] : null;
            boolean aroundUniform = aroundFace == null || aroundFace.uniformValue();
            int aroundUniformVal = aroundFace == null ? UNKNOWN : (aroundUniform ? aroundFace.uniformCell() : 0);
            while (activeSlices != 0) {
                int slice = Integer.numberOfTrailingZeros(activeSlices); activeSlices &= activeSlices - 1;
                int rowBase = slice * 16, vMask = 0;
                boolean boundary = (f & 1) == 0 ? slice == 0 : slice == 15;
                for (int v = 0; v < 16; v++) {
                    long bits = rows[rowBase + v];
                    if (bits == 0L) continue;
                    vMask |= 1 << v;
                    int vOff = v * 16;
                    int iBase = axis == 0 ? (slice | (v << 4)) : (axis == 1 ? (v | (slice << 8)) : ((slice << 4) | (v << 8)));
                    while (bits != 0L) {
                        int u = Long.numberOfTrailingZeros(bits); bits &= bits - 1;
                        int x = axis == 0 ? slice : (axis == 1 ? v : u);
                        int y = axis == 0 ? u : (axis == 1 ? slice : v);
                        int z = axis == 0 ? v : (axis == 1 ? u : slice);
                        int i = iBase + u * iStep, val = fluidCells[i], id = val >>> 8, own = val & 255;
                        int nbVal = boundary
                                ? (aroundUniform ? aroundUniformVal : aroundFace.cell(((x + sx) & 15) | (((z + sz) & 15) << 4) | (((y + sy) & 15) << 8)))
                                : fluidCells[i + cStep];
                        int fl = TerrainRebaker.faceLightByte(own, nbVal);
                        int mat = matPerCell[i], tn = tintPerCell[i], layer = fLayerOcc[id] & 3, unshaded = fColor[id];
                        int idx = vOff + u;
                        sliceKeys[idx] = TileMesher.binarySurfaceKey(mat, unshaded, tn, layer, fl);
                        sliceMetas[idx] = mat | (fl << 16) | (f << 24) | (layer << 27);
                        sliceColors[idx] = mat == 0 ? TileMesher.shadeFaceColor(unshaded, f) : tn;
                        if (hasDrops && f != 2) {
                            int d = Byte.toUnsignedInt(fluidDrops[i]);
                            sliceDropKeys[idx] = f == 3 ? d : (d == 0 ? 0 : (d << 8) | y);
                        }
                    }
                }
                if (vMask != 0) ctx.mergeSlice(16, f, slice, vMask, hasDrops);
            }
        }
        return (exposed ? 1 : 0) | ((missingCount & 0x7fff) << 1) | (tintedCount << 16);
    }

    private static boolean hasAirNeighbor(long[] present, long[] emptyAdj, IdNode[] around) {
        final int W = 18;
        for (int y = 0; y < 16; y++) {
            int yPad = (y + 1) * W;
            for (int z = 0; z < 16; z++) {
                int row = yPad + z + 1;
                long p = present[row];
                if (p == 0L) continue;
                long core = p >>> 1;
                long adj = (emptyAdj[row] >>> 2) | (emptyAdj[row] & 0xffffL)
                        | (emptyAdj[row - W] >>> 1) | (emptyAdj[row + W] >>> 1)
                        | (emptyAdj[row - 1] >>> 1) | (emptyAdj[row + 1] >>> 1);
                if ((core & adj) != 0L) return true;
            }
        }
        if (around == null) return false;
        for (int f = 0; f < 6; f++) {
            IdNode nb = around[f];
            if (nb == null || !nb.paletteContains(EMPTY)) continue;
            if (nb.uniformValue()) {
                if (anyOnBoundaryFace(present, f)) return true;
                continue;
            }
            if (!anyOnBoundaryFace(present, f)) continue;
            for (int a = 0; a < 16; a++) {
                for (int b = 0; b < 16; b++) {
                    int x = f == 0 ? 0 : f == 1 ? 15 : b;
                    int y = f == 2 ? 0 : f == 3 ? 15 : a;
                    int z = f == 4 ? 0 : f == 5 ? 15 : (f < 2 ? b : a);
                    if ((present[(y + 1) * W + (z + 1)] & (1L << (x + 1))) == 0L) continue;
                    int nx = (x + stepX(f)) & 15, ny = (y + stepY(f)) & 15, nz = (z + stepZ(f)) & 15;
                    if (nb.state(nx | (nz << 4) | (ny << 8)) == EMPTY) return true;
                }
            }
        }
        return false;
    }

    private static boolean anyOnBoundaryFace(long[] present, int face) {
        final int W = 18;
        switch (face) {
            case 0 -> { for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) if ((present[(y + 1) * W + z + 1] & 2L) != 0L) return true; }
            case 1 -> { for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) if ((present[(y + 1) * W + z + 1] & (1L << 16)) != 0L) return true; }
            case 2 -> { for (int z = 0; z < 16; z++) if (present[W + z + 1] != 0L) return true; }
            case 3 -> { for (int z = 0; z < 16; z++) if (present[16 * W + z + 1] != 0L) return true; }
            case 4 -> { for (int y = 0; y < 16; y++) if (present[(y + 1) * W + 1] != 0L) return true; }
            default -> { for (int y = 0; y < 16; y++) if (present[(y + 1) * W + 16] != 0L) return true; }
        }
        return false;
    }

    private static long lookupCoarseTinted(
            int id, int biome, boolean fluid, int[] state, int sOff, int n,
            TileMesher.BinaryIdContext ctx, WindowTintResolver tintResolver) {
        int base = sOff;
        if (state[base + n + id] == biome) {
            return (Integer.toUnsignedLong(state[base + 2 * n + id]) << 32) | Integer.toUnsignedLong(state[base + 3 * n + id]);
        }
        if (state[base + 4 * n + id] == biome) {
            return (Integer.toUnsignedLong(state[base + 5 * n + id]) << 32) | Integer.toUnsignedLong(state[base + 6 * n + id]);
        }
        var captured = tintResolver.resolve(id, biome, fluid);
        int mat = ctx.bindMaterial(captured.key()), tn = captured.tint();
        state[base + 4 * n + id] = state[base + n + id];
        state[base + 5 * n + id] = state[base + 2 * n + id];
        state[base + 6 * n + id] = state[base + 3 * n + id];
        state[base + n + id] = biome;
        state[base + 2 * n + id] = mat;
        state[base + 3 * n + id] = tn;
        return (Integer.toUnsignedLong(mat) << 32) | Integer.toUnsignedLong(tn);
    }

    private static int lightOf(int cell, int unknown) {
        return cell == UNKNOWN ? unknown : cell & 255;
    }

    private static int stepX(int f) { return f == 0 ? -1 : f == 1 ? 1 : 0; }
    private static int stepY(int f) { return f == 2 ? -1 : f == 3 ? 1 : 0; }
    private static int stepZ(int f) { return f == 4 ? -1 : f == 5 ? 1 : 0; }
    private static int stepOffset(int f, int w, int p) {
        return switch (f) { case 0 -> -1; case 1 -> 1; case 2 -> -p; case 3 -> p; case 4 -> -w; default -> w; };
    }
    private static int coarseStep(int f) {
        return switch (f) { case 0 -> -1; case 1 -> 1; case 2 -> -256; case 3 -> 256; case 4 -> -16; default -> 16; };
    }
}
