package dev.farfield.client.material;

import java.util.Arrays;
import java.util.List;

/** Bounded six-view software projection. Independent of the game and GPU APIs. */
public final class ProjectedModel {
    public static final int SIZE = 16;
    public static final int MAX_QUADS = 512;
    private static final int MAX_PIXEL_LAYERS = 64;
    private static final ThreadLocal<ProjectScratch> SCRATCH = ThreadLocal.withInitial(ProjectScratch::new);

    private static final class ProjectScratch {
        final float[] s = new float[4], t = new float[4], depth = new float[4];
        final int[] counts = new int[SIZE * SIZE];
        final float[] firstDepth = new float[SIZE * SIZE];
        final int[] firstColor = new int[SIZE * SIZE];
        final int[] firstMeta = new int[SIZE * SIZE];
        final int[] ovHead = new int[SIZE * SIZE];
        float[] ovDepth = new float[1024];
        int[] ovColor = new int[1024];
        int[] ovMeta = new int[1024];
        int[] ovNext = new int[1024];
        int ovUsed;
        final float[] sortDepth = new float[MAX_PIXEL_LAYERS];
        final int[] sortColor = new int[MAX_PIXEL_LAYERS];
        final int[] sortMeta = new int[MAX_PIXEL_LAYERS];
        float triOriginS, triOriginT, triAx, triAy, triBx, triBy, triDenom, triRecip;
        boolean triWhite;
        float sampledDepth;
        int sampledColor;

        int allocOverflow() {
            int idx = ovUsed++;
            if (idx >= ovDepth.length) {
                int nextCap = ovDepth.length * 2;
                ovDepth = Arrays.copyOf(ovDepth, nextCap);
                ovColor = Arrays.copyOf(ovColor, nextCap);
                ovMeta = Arrays.copyOf(ovMeta, nextCap);
                ovNext = Arrays.copyOf(ovNext, nextCap);
            }
            return idx;
        }
    }

    public record Texture(int width, int height, int[] argb) {
        public Texture {
            if (width < 1 || height < 1 || (long) width * height != argb.length)
                throw new IllegalArgumentException("Invalid model texture");
            argb = argb.clone();
        }
        @Override public int[] argb() { return argb.clone(); }
        int sample(float u, float v) {
            int x = Math.clamp((int) Math.floor(u * width), 0, width - 1);
            int y = Math.clamp((int) Math.floor(v * height), 0, height - 1);
            return argb[x + y * width];
        }
    }
    public record Surface(float[] positions, float[] uv, int[] colors, Texture texture, boolean tinted, int layer) {
        public Surface {
            if (positions.length != 12 || uv.length != 8 || colors.length != 4 || layer < 0 || layer > 2)
                throw new IllegalArgumentException("Invalid projected surface");
            for (float value : positions) if (!Float.isFinite(value) || value < -1.5f || value > 2.5f)
                throw new IllegalArgumentException("Unbounded model geometry");
            for (float value : uv) if (!Float.isFinite(value)) throw new IllegalArgumentException("Invalid model UV");
            positions = positions.clone(); uv = uv.clone(); colors = colors.clone();
        }
        @Override public float[] positions() { return positions.clone(); }
        @Override public float[] uv() { return uv.clone(); }
        @Override public int[] colors() { return colors.clone(); }
    }

    /** Premultiplied coefficients: final RGB = (base RGB + tint RGB * world tint) / alpha. */
    public static final class Face {
        private final int[] base, tint;
        private final float depth;
        private final int bounds; // Four 5-bit coordinates: min S/T inclusive, max S/T exclusive.
        private final int layer;
        private final boolean occludes, geometryOnly;
        private final int hash;
        Face(int[] base, int[] tint, float depth, int bounds, int layer, boolean occludes, boolean geometryOnly) {
            this.base = base.clone(); this.tint = tint.clone(); this.depth = depth;
            this.bounds = bounds; this.layer = layer; this.occludes = occludes; this.geometryOnly = geometryOnly;
            hash = 31 * (31 * (31 * Arrays.hashCode(base) + Arrays.hashCode(tint)) + Float.hashCode(depth))
                    + bounds + layer * 7 + (occludes ? 1 : 0) + (geometryOnly ? 2 : 0);
        }
        public int[] base() { return base.clone(); }
        public int[] tint() { return tint.clone(); }
        public float depth() { return depth; }
        public int bounds() { return bounds; }
        public int layer() { return layer; }
        public boolean occludes() { return occludes; }
        public boolean geometryOnly() { return geometryOnly; }
        public int coveredPixels() { int n = 0; for (int pixel : base) if ((pixel >>> 24) != 0) n++; return n; }
        public boolean empty() { return bounds == 0; }
        public Face geometryOnlyCopy() { return new Face(base, tint, depth, bounds, layer, occludes, true); }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            return other instanceof Face face && bounds == face.bounds && depth == face.depth && layer == face.layer
                    && occludes == face.occludes && geometryOnly == face.geometryOnly
                    && Arrays.equals(base, face.base) && Arrays.equals(tint, face.tint);
        }
    }
    private ProjectedModel() {}

    public static Face[] bake(List<Surface> surfaces) {
        if (surfaces.size() > MAX_QUADS) throw new IllegalArgumentException("Model exceeds projection quad budget");
        Face[] result = new Face[6];
        for (int face = 0; face < 6; face++) result[face] = project(surfaces, face);
        return result;
    }

    /** Live atlas sampling is exact for one axis-aligned rectangular face, without first-frame alpha clipping. */
    public static Face liveTextureFace(Surface surface, int face) {
        if (face < 0 || face > 5) throw new IllegalArgumentException("Invalid face");
        float[] p=surface.positions;
        float plane=p[face/2];
        float minS=1,maxS=0,minT=1,maxT=0;
        for(int corner=0;corner<4;corner++) {
            if (Math.abs(p[corner*3+face/2]-plane)>.00001f) throw new IllegalArgumentException("Animated face is not planar");
            for(int axis=0;axis<3;axis++) if(p[corner*3+axis]<0 || p[corner*3+axis]>1)
                throw new IllegalArgumentException("Animated face extends outside its cell");
            float s=FaceUv.s(face,p[corner*3],p[corner*3+1],p[corner*3+2]);
            float t=FaceUv.t(face,p[corner*3],p[corner*3+1],p[corner*3+2]);
            minS=Math.min(minS,s);maxS=Math.max(maxS,s);minT=Math.min(minT,t);maxT=Math.max(maxT,t);
        }
        if(maxS-minS<.00001f || maxT-minT<.00001f) throw new IllegalArgumentException("Degenerate animated face");
        int corners=0;
        for(int corner=0;corner<4;corner++) {
            float s=FaceUv.s(face,p[corner*3],p[corner*3+1],p[corner*3+2]);
            float t=FaceUv.t(face,p[corner*3],p[corner*3+1],p[corner*3+2]);
            if(s!=minS && s!=maxS || t!=minT && t!=maxT) throw new IllegalArgumentException("Animated face is not rectangular");
            corners|=1<<((s==maxS?1:0)+(t==maxT?2:0));
        }
        if(corners!=15) throw new IllegalArgumentException("Animated face repeats a corner");
        var geometry=new Surface(p,surface.uv,new int[]{-1,-1,-1,-1},new Texture(1,1,new int[]{-1}),false,surface.layer);
        var projected=project(List.of(geometry),face);
        if(projected.empty()) throw new IllegalArgumentException("Animated face has inconsistent winding");
        // Animated alpha may expose previously hidden neighbours. Never use it as a permanent occluder.
        return new Face(projected.base,projected.tint,projected.depth,projected.bounds,projected.layer,false,true);
    }

    /** Coincident live atlas layers share a silhouette while retaining independent UVs and tint. */
    public static Face liveTextureFaces(List<Surface> surfaces, int face) {
        if (surfaces.isEmpty() || surfaces.size() > SharedModelBaker.MAX_LIVE_LAYERS)
            throw new IllegalArgumentException("Unsupported live layer count");
        Face first = liveTextureFace(surfaces.getFirst(), face);
        int layer=first.layer;
        for(int index=1;index<surfaces.size();index++) {
            Face next=liveTextureFace(surfaces.get(index),face);
            if(first.depth!=next.depth || !Arrays.equals(first.base,next.base))
                throw new IllegalArgumentException("Live atlas layers do not share a silhouette");
            layer=Math.max(layer,next.layer);
        }
        return new Face(first.base,first.tint,first.depth,first.bounds,layer,false,true);
    }

    private static Face project(List<Surface> surfaces, int face) {
        var scratch = SCRATCH.get();
        int[] counts = scratch.counts;
        Arrays.fill(counts, 0);
        scratch.ovUsed = 0;
        int order = 0;
        int faceHalf = face / 2;
        float normalSign = (face & 1) == 0 ? -1f : 1f;
        for (Surface surface : surfaces) {
            if (rasterizeSurface(scratch, surface, face, faceHalf, normalSign, order)) {
                order++;
            }
        }
        return compositeFace(scratch);
    }

    private static boolean rasterizeSurface(ProjectScratch scratch, Surface surface, int face, int faceHalf, float normalSign, int order) {
        float[] p = surface.positions;
        float ax = p[3]-p[0], ay = p[4]-p[1], az = p[5]-p[2];
        float bx = p[6]-p[0], by = p[7]-p[1], bz = p[8]-p[2];
        float normal = switch (faceHalf) { case 0 -> ay*bz-az*by; case 1 -> az*bx-ax*bz; default -> ax*by-ay*bx; };
        if (normal * normalSign <= 0.000001f) return false;
        float[] s = scratch.s, t = scratch.t, depth = scratch.depth;
        float minS = 1, minT = 1, maxS = 0, maxT = 0;
        for (int corner = 0; corner < 4; corner++) {
            float x=p[corner*3], y=p[corner*3+1], z=p[corner*3+2];
            float sc = switch(face) { case 0,3 -> z; case 1,2 -> 1-z; case 4 -> 1-x; default -> x; };
            float tc = face == 2 || face == 3 ? x : y;
            float axis = faceHalf == 0 ? x : faceHalf == 1 ? y : z;
            s[corner] = sc;
            t[corner] = tc;
            depth[corner] = (face&1)==0 ? axis : 1-axis;
            minS=Math.min(minS,sc); maxS=Math.max(maxS,sc);
            minT=Math.min(minT,tc); maxT=Math.max(maxT,tc);
        }
        int x0=Math.clamp((int)Math.floor(minS*SIZE),0,SIZE), x1=Math.clamp((int)Math.ceil(maxS*SIZE),0,SIZE);
        int y0=Math.clamp((int)Math.floor(minT*SIZE),0,SIZE), y1=Math.clamp((int)Math.ceil(maxT*SIZE),0,SIZE);
        if (x0 >= x1 || y0 >= y1) return true;
        int meta = (order << 3) | (surface.layer << 1) | (surface.tinted ? 1 : 0);
        boolean hasTri0 = prepareTriangle(scratch, s, t, surface.colors, 0, 1, 2);
        float t0OrigS = scratch.triOriginS, t0OrigT = scratch.triOriginT;
        float t0Ax = scratch.triAx, t0Ay = scratch.triAy, t0Bx = scratch.triBx, t0By = scratch.triBy;
        float t0Denom = scratch.triDenom, t0Recip = scratch.triRecip;
        boolean t0White = scratch.triWhite;
        boolean hasTri1 = prepareTriangle(scratch, s, t, surface.colors, 0, 2, 3);
        float t1OrigS = scratch.triOriginS, t1OrigT = scratch.triOriginT;
        float t1Ax = scratch.triAx, t1Ay = scratch.triAy, t1Bx = scratch.triBx, t1By = scratch.triBy;
        float t1Denom = scratch.triDenom, t1Recip = scratch.triRecip;
        boolean t1White = scratch.triWhite;
        int[] counts = scratch.counts, firstColor = scratch.firstColor, firstMeta = scratch.firstMeta, ovHead = scratch.ovHead;
        float[] firstDepth = scratch.firstDepth;
        for (int y = y0; y < y1; y++) {
            float pt = (y + .5f) / SIZE;
            int rowOff = y * SIZE;
            for (int x = x0; x < x1; x++) {
                float ps = (x + .5f) / SIZE;
                boolean hit = hasTri0 && sampleInto(scratch, surface, depth, 0, 1, 2,
                        t0OrigS, t0OrigT, t0Ax, t0Ay, t0Bx, t0By, t0Denom, t0Recip, t0White, ps, pt);
                if (!hit && hasTri1) {
                    hit = sampleInto(scratch, surface, depth, 0, 2, 3,
                            t1OrigS, t1OrigT, t1Ax, t1Ay, t1Bx, t1By, t1Denom, t1Recip, t1White, ps, pt);
                }
                if (!hit) continue;
                int color = scratch.sampledColor;
                if ((color >>> 24) == 0) continue;
                float sDepth = scratch.sampledDepth;
                int index = x + rowOff;
                int count = counts[index];
                if (count == 0) {
                    firstDepth[index] = sDepth;
                    firstColor[index] = color;
                    firstMeta[index] = meta;
                    counts[index] = 1;
                } else {
                    if (count >= MAX_PIXEL_LAYERS) throw new IllegalArgumentException("Model exceeds projection layer budget");
                    if (count == 1) ovHead[index] = -1;
                    int slot = scratch.allocOverflow();
                    scratch.ovDepth[slot] = sDepth;
                    scratch.ovColor[slot] = color;
                    scratch.ovMeta[slot] = meta;
                    scratch.ovNext[slot] = ovHead[index];
                    ovHead[index] = slot;
                    counts[index] = count + 1;
                }
            }
        }
        return true;
    }

    private static Face compositeFace(ProjectScratch scratch) {
        int[] counts = scratch.counts, firstColor = scratch.firstColor, firstMeta = scratch.firstMeta, ovHead = scratch.ovHead;
        float[] firstDepth = scratch.firstDepth;
        int[] base=new int[SIZE*SIZE], tint=new int[SIZE*SIZE];
        int minX=SIZE,minY=SIZE,maxX=0,maxY=0, covered=0, layer=0;
        boolean occludes=true;
        double depthSum=0;
        float[] sortDepth = scratch.sortDepth;
        int[] sortColor = scratch.sortColor, sortMeta = scratch.sortMeta;
        float[] ovDepth = scratch.ovDepth;
        int[] ovColor = scratch.ovColor, ovMeta = scratch.ovMeta, ovNext = scratch.ovNext;
        for(int i=0;i<counts.length;i++) {
            int count = counts[i];
            if(count==0) { occludes=false; continue; }
            double a=0,br=0,bg=0,bb=0,tr=0,tg=0,tb=0;
            float nearestDepth;
            int nearestLayer;
            if (count == 1) {
                int color = firstColor[i];
                int m = firstMeta[i];
                int sLayer = (m >>> 1) & 3;
                boolean tinted = (m & 1) != 0;
                layer = Math.max(layer, sLayer);
                double alpha = (color >>> 24) / 255.0;
                double r = ((color >>> 16) & 255) * alpha, g = ((color >>> 8) & 255) * alpha, b = (color & 255) * alpha;
                if (tinted) { tr = r; tg = g; tb = b; } else { br = r; bg = g; bb = b; }
                a = alpha;
                nearestDepth = firstDepth[i];
                nearestLayer = sLayer;
            } else {
                sortDepth[0] = firstDepth[i];
                sortColor[0] = firstColor[i];
                sortMeta[0] = firstMeta[i];
                int k = 1;
                for (int cur = ovHead[i]; cur >= 0; cur = ovNext[cur]) {
                    sortDepth[k] = ovDepth[cur];
                    sortColor[k] = ovColor[cur];
                    sortMeta[k] = ovMeta[cur];
                    k++;
                }
                for (int pIdx = 1; pIdx < count; pIdx++) {
                    float kd = sortDepth[pIdx];
                    int kc = sortColor[pIdx];
                    int km = sortMeta[pIdx];
                    int ko = km >>> 3;
                    int j = pIdx - 1;
                    while (j >= 0) {
                        int dc = Double.compare(kd, sortDepth[j]);
                        if (dc > 0 || (dc == 0 && (sortMeta[j] >>> 3) > ko)) {
                            sortDepth[j + 1] = sortDepth[j];
                            sortColor[j + 1] = sortColor[j];
                            sortMeta[j + 1] = sortMeta[j];
                            j--;
                        } else {
                            break;
                        }
                    }
                    sortDepth[j + 1] = kd;
                    sortColor[j + 1] = kc;
                    sortMeta[j + 1] = km;
                }
                for (int pIdx = 0; pIdx < count; pIdx++) {
                    int color = sortColor[pIdx];
                    int m = sortMeta[pIdx];
                    int sLayer = (m >>> 1) & 3;
                    boolean tinted = (m & 1) != 0;
                    layer=Math.max(layer,sLayer);
                    double alpha=(color>>>24)/255.0, inverse=1-alpha;
                    br*=inverse;bg*=inverse;bb*=inverse;tr*=inverse;tg*=inverse;tb*=inverse;
                    double r=((color>>>16)&255)*alpha, g=((color>>>8)&255)*alpha, b=(color&255)*alpha;
                    if(tinted){tr+=r;tg+=g;tb+=b;} else {br+=r;bg+=g;bb+=b;}
                    a=alpha+a*inverse;
                }
                nearestDepth = sortDepth[count - 1];
                nearestLayer = (sortMeta[count - 1] >>> 1) & 3;
            }
            if(a<=0) {occludes=false;continue;}
            // A cutout draw layer does not imply holes: grass sides include an
            // opaque backing. Complete boundary coverage can hide neighbours;
            // translucent layers and actual cutout holes still cannot.
            occludes &= a>.999 && nearestDepth<=.001 && nearestLayer!=2;
            depthSum+=nearestDepth;covered++;
            int px = i & 15, py = i >>> 4;
            minX=Math.min(minX,px);minY=Math.min(minY,py);maxX=Math.max(maxX,px+1);maxY=Math.max(maxY,py+1);
            base[i]=pack(a*255,br,bg,bb);tint[i]=pack(0,tr,tg,tb);
        }
        // Match the silhouette grid: a flat 8/9-height fluid side and its top
        // must end on the same projected edge instead of leaving a thin gap.
        float depthOut=covered==0?0:Math.round((float)Math.clamp(depthSum/covered,0,1)*SIZE)/(float)SIZE;
        int bounds=covered==0?0:minX | minY<<5 | maxX<<10 | maxY<<15;
        return new Face(base,tint,depthOut,bounds,layer,occludes && covered==SIZE*SIZE,false);
    }

    private static boolean prepareTriangle(ProjectScratch scratch, float[] s, float[] t, int[] colors, int a, int b, int c) {
        float ax = t[b] - t[c], ay = s[c] - s[b], bx = t[c] - t[a], by = s[a] - s[c];
        float denominator = ax * by + ay * (t[a] - t[c]);
        if (Math.abs(denominator) < 1e-9) return false;
        // Bounded geometry and the degeneracy guard keep this reciprocal finite.
        // Only powers of two have an exact reciprocal: arbitrary reciprocals can
        // move a texture lookup or cutout across a boundary after float rounding.
        scratch.triOriginS = s[c];
        scratch.triOriginT = t[c];
        scratch.triAx = ax;
        scratch.triAy = ay;
        scratch.triBx = bx;
        scratch.triBy = by;
        scratch.triDenom = denominator;
        scratch.triRecip = (Float.floatToRawIntBits(denominator) & 0x7fffff) == 0 ? 1f / denominator : 0f;
        scratch.triWhite = colors[a] == -1 && colors[b] == -1 && colors[c] == -1;
        return true;
    }

    private static boolean sampleInto(ProjectScratch scratch, Surface q, float[] depth, int a, int b, int c,
                                      float originS, float originT, float ax, float ay, float bx, float by,
                                      float denominator, float reciprocal, boolean whiteVertexColor,
                                      float x, float y) {
        float dx = x - originS, dy = y - originT;
        float wa = ax * dx + ay * dy, wb = bx * dx + by * dy;
        if (reciprocal != 0f) { wa *= reciprocal; wb *= reciprocal; }
        else { wa /= denominator; wb /= denominator; }
        float wc = 1 - wa - wb;
        if (wa < -.00001 || wb < -.00001 || wc < -.00001) return false;
        float[] uv = q.uv;
        float u = uv[a * 2] * wa + uv[b * 2] * wb + uv[c * 2] * wc;
        float v = uv[a * 2 + 1] * wa + uv[b * 2 + 1] * wb + uv[c * 2 + 1] * wc;
        int pixel = q.texture.sample(u, v), color = pixel;
        // Interpolated white stays white after 8-bit rounding for accepted
        // barycentrics. Preserve general interpolation for every other color.
        if (!whiteVertexColor) {
            color = 0;
            int[] cols = q.colors;
            for (int shift = 0; shift < 32; shift += 8) {
                float vertex = ((cols[a] >>> shift) & 255) * wa + ((cols[b] >>> shift) & 255) * wb + ((cols[c] >>> shift) & 255) * wc;
                color |= Math.clamp(Math.round(((pixel >>> shift) & 255) * vertex / 255f), 0, 255) << shift;
            }
        }
        if (q.layer == 1 && (color >>> 24) < 128) return false;
        scratch.sampledDepth = depth[a] * wa + depth[b] * wb + depth[c] * wc;
        scratch.sampledColor = color;
        return true;
    }
    private static int pack(double a,double r,double g,double b) {
        return Math.clamp((int)Math.round(a),0,255)<<24 | Math.clamp((int)Math.round(r),0,255)<<16
                | Math.clamp((int)Math.round(g),0,255)<<8 | Math.clamp((int)Math.round(b),0,255);
    }
}
