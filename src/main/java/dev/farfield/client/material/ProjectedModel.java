package dev.farfield.client.material;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/** Bounded six-view software projection. Independent of the game and GPU APIs. */
public final class ProjectedModel {
    public static final int SIZE = 16;
    public static final int MAX_QUADS = 512;
    private static final int MAX_PIXEL_LAYERS = 64;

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
    private record Sample(float depth, int color, boolean tinted, int layer, int order) {}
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
        @SuppressWarnings("unchecked") List<Sample>[] pixels = new List[SIZE * SIZE];
        int order = 0;
        for (Surface surface : surfaces) {
            float[] p = surface.positions;
            float ax = p[3]-p[0], ay = p[4]-p[1], az = p[5]-p[2];
            float bx = p[6]-p[0], by = p[7]-p[1], bz = p[8]-p[2];
            float normal = switch (face / 2) { case 0 -> ay*bz-az*by; case 1 -> az*bx-ax*bz; default -> ax*by-ay*bx; };
            if (normal * ((face & 1) == 0 ? -1 : 1) <= 0.000001f) continue;
            float[] s = new float[4], t = new float[4], depth = new float[4];
            float minS = 1, minT = 1, maxS = 0, maxT = 0;
            for (int corner = 0; corner < 4; corner++) {
                float x=p[corner*3], y=p[corner*3+1], z=p[corner*3+2];
                s[corner] = switch(face) { case 0,3 -> z; case 1,2 -> 1-z; case 4 -> 1-x; default -> x; };
                t[corner] = face == 2 || face == 3 ? x : y;
                float axis = face/2 == 0 ? x : face/2 == 1 ? y : z;
                depth[corner] = (face&1)==0 ? axis : 1-axis;
                minS=Math.min(minS,s[corner]); maxS=Math.max(maxS,s[corner]);
                minT=Math.min(minT,t[corner]); maxT=Math.max(maxT,t[corner]);
            }
            int x0=Math.clamp((int)Math.floor(minS*SIZE),0,SIZE), x1=Math.clamp((int)Math.ceil(maxS*SIZE),0,SIZE);
            int y0=Math.clamp((int)Math.floor(minT*SIZE),0,SIZE), y1=Math.clamp((int)Math.ceil(maxT*SIZE),0,SIZE);
            Triangle first=Triangle.prepare(s,t,surface.colors,0,1,2),second=Triangle.prepare(s,t,surface.colors,0,2,3);
            for (int y=y0;y<y1;y++) for(int x=x0;x<x1;x++) {
                float ps=(x+.5f)/SIZE, pt=(y+.5f)/SIZE;
                Sample sample = sample(surface,first,depth,ps,pt,order);
                if(sample==null) sample=sample(surface,second,depth,ps,pt,order);
                if(sample==null || (sample.color>>>24)==0) continue;
                int index=x+y*SIZE;
                if(pixels[index]==null) pixels[index]=new ArrayList<>();
                if(pixels[index].size()>=MAX_PIXEL_LAYERS) throw new IllegalArgumentException("Model exceeds projection layer budget");
                pixels[index].add(sample);
            }
            order++;
        }
        int[] base=new int[SIZE*SIZE], tint=new int[SIZE*SIZE];
        int minX=SIZE,minY=SIZE,maxX=0,maxY=0, covered=0, layer=0;
        boolean occludes=true;
        double depthSum=0;
        for(int i=0;i<pixels.length;i++) {
            var samples=pixels[i];
            if(samples==null) { occludes=false; continue; }
            // Back to front; equal-depth model overlays retain their source order.
            samples.sort(Comparator.comparingDouble(Sample::depth).reversed().thenComparingInt(Sample::order));
            double a=0,br=0,bg=0,bb=0,tr=0,tg=0,tb=0;
            for(Sample sample:samples) {
                layer=Math.max(layer,sample.layer);
                double alpha=(sample.color>>>24)/255.0, inverse=1-alpha;
                br*=inverse;bg*=inverse;bb*=inverse;tr*=inverse;tg*=inverse;tb*=inverse;
                double r=((sample.color>>>16)&255)*alpha, g=((sample.color>>>8)&255)*alpha, b=(sample.color&255)*alpha;
                if(sample.tinted){tr+=r;tg+=g;tb+=b;} else {br+=r;bg+=g;bb+=b;}
                a=alpha+a*inverse;
            }
            if(a<=0) {occludes=false;continue;}
            Sample nearest=samples.getLast();
            // A cutout draw layer does not imply holes: grass sides include an
            // opaque backing. Complete boundary coverage can hide neighbours;
            // translucent layers and actual cutout holes still cannot.
            occludes &= a>.999 && nearest.depth<=.001 && nearest.layer!=2;
            depthSum+=nearest.depth;covered++;
            minX=Math.min(minX,i%SIZE);minY=Math.min(minY,i/SIZE);maxX=Math.max(maxX,i%SIZE+1);maxY=Math.max(maxY,i/SIZE+1);
            base[i]=pack(a*255,br,bg,bb);tint[i]=pack(0,tr,tg,tb);
        }
        // Match the silhouette grid: a flat 8/9-height fluid side and its top
        // must end on the same projected edge instead of leaving a thin gap.
        float depth=covered==0?0:Math.round((float)Math.clamp(depthSum/covered,0,1)*SIZE)/(float)SIZE;
        int bounds=covered==0?0:minX | minY<<5 | maxX<<10 | maxY<<15;
        return new Face(base,tint,depth,bounds,layer,occludes && covered==SIZE*SIZE,false);
    }
    private record Triangle(int a,int b,int c,float originS,float originT,
                            float ax,float ay,float bx,float by,float denominator,float reciprocal,boolean whiteVertexColor) {
        static Triangle prepare(float[] s,float[] t,int[] colors,int a,int b,int c) {
            float ax=t[b]-t[c],ay=s[c]-s[b],bx=t[c]-t[a],by=s[a]-s[c];
            float denominator=ax*by+ay*(t[a]-t[c]);
            if(Math.abs(denominator)<1e-9) return null;
            // Bounded geometry and the degeneracy guard keep this reciprocal finite.
            // Only powers of two have an exact reciprocal: arbitrary reciprocals can
            // move a texture lookup or cutout across a boundary after float rounding.
            float reciprocal=(Float.floatToRawIntBits(denominator)&0x7fffff)==0?1f/denominator:0;
            return new Triangle(a,b,c,s[c],t[c],ax,ay,bx,by,denominator,reciprocal,
                    colors[a]==-1 && colors[b]==-1 && colors[c]==-1);
        }
    }

    private static Sample sample(Surface q,Triangle triangle,float[] depth,float x,float y,int order) {
        if(triangle==null)return null;
        int a=triangle.a,b=triangle.b,c=triangle.c;
        float dx=x-triangle.originS,dy=y-triangle.originT;
        float wa=triangle.ax*dx+triangle.ay*dy,wb=triangle.bx*dx+triangle.by*dy;
        if(triangle.reciprocal!=0) {wa*=triangle.reciprocal;wb*=triangle.reciprocal;}
        else {wa/=triangle.denominator;wb/=triangle.denominator;}
        float wc=1-wa-wb;
        if(wa<-.00001 || wb<-.00001 || wc<-.00001) return null;
        float u=q.uv[a*2]*wa+q.uv[b*2]*wb+q.uv[c*2]*wc, v=q.uv[a*2+1]*wa+q.uv[b*2+1]*wb+q.uv[c*2+1]*wc;
        int pixel=q.texture.sample(u,v), color=pixel;
        // Interpolated white stays white after 8-bit rounding for accepted
        // barycentrics. Preserve general interpolation for every other color.
        if(!triangle.whiteVertexColor) {
            color=0;
            for(int shift=0;shift<32;shift+=8) {
                float vertex=((q.colors[a]>>>shift)&255)*wa+((q.colors[b]>>>shift)&255)*wb+((q.colors[c]>>>shift)&255)*wc;
                color|=Math.clamp(Math.round(((pixel>>>shift)&255)*vertex/255f),0,255)<<shift;
            }
        }
        if(q.layer==1 && (color>>>24)<128) return null;
        return new Sample(depth[a]*wa+depth[b]*wb+depth[c]*wc,color,q.tinted,q.layer,order);
    }
    private static int pack(double a,double r,double g,double b) {
        return Math.clamp((int)Math.round(a),0,255)<<24 | Math.clamp((int)Math.round(r),0,255)<<16
                | Math.clamp((int)Math.round(g),0,255)<<8 | Math.clamp((int)Math.round(b),0,255);
    }
}
