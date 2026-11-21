package dev.farfield.client.render;

import dev.farfield.lod.QuadMesh;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Compact GPU bytes saved with a verified hot terrain snapshot. Material IDs remain local. */
public final class PackedGeometry {
    public static final long MAX_UPLOAD_WORK_BYTES=64L*1024*1024;
    public static final class Part {
        private final int quadCount;
        private final int bytes;
        private final boolean rectangle;
        private final boolean detailAttributes;
        private final int layerMask;
        private final float centerX;
        private final float centerY;
        private final float centerZ;
        private final byte[] data;
        private final int format;
        private final boolean compressed;
        private final int materialCount;
        private final boolean faceOrdered;
        private volatile boolean opaqueFaceGroupsReady;
        private OpaqueFaceGroups opaqueFaceGroups;
        public Part(int quadCount,int bytes,boolean rectangle,boolean detailAttributes,int layerMask,float centerX,float centerY,float centerZ,byte[] data) {
            this(quadCount,bytes,rectangle,detailAttributes,layerMask,centerX,centerY,centerZ,data,rectangle?1:detailAttributes?3:0);
        }
        public Part(int quadCount, int bytes, boolean rectangle, boolean detailAttributes, int layerMask, float centerX, float centerY, float centerZ, byte[] data, int format) {this(quadCount, bytes, rectangle, detailAttributes, layerMask, centerX, centerY, centerZ, data, format,false,null,false,false);}
        private Part(int quadCount, int bytes, boolean rectangle, boolean detailAttributes, int layerMask, float centerX, float centerY, float centerZ, byte[] data, int format,boolean ownsData,OpaqueFaceGroups precomputedFaceGroups,boolean faceGroupsPrecomputed,boolean faceOrdered) {
            int stride = PagedGeometryCodec.stride(format);
            long payload=(long)quadCount*stride;
            int matCount=quadCount;
            if(format==PagedGeometryCodec.DICTIONARY){
                if(data==null||data.length<16)throw new IllegalArgumentException("Truncated geometry dictionary");
                var header=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
                int entries=header.getInt(4);
                matCount=entries;
                if(entries<=0||entries>quadCount||header.getInt(0)!=4+quadCount*2)
                    throw new IllegalArgumentException("Invalid geometry dictionary");
                payload+=16L+entries*8L;
                if(payload>data.length)throw new IllegalArgumentException("Truncated geometry dictionary entries");
                if(!ownsData)for(int i=0;i<quadCount;i++)if(Integer.compareUnsigned(header.getInt(20+i*8),entries)>=0)
                    throw new IllegalArgumentException("Invalid geometry dictionary index");
            }
            if(format==PagedGeometryCodec.DIRECT_8B||format==PagedGeometryCodec.DIRECT_8B_CELL){
                if(data==null||data.length<quadCount*8+4)throw new IllegalArgumentException("Truncated direct 8B geometry");
                var tail=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
                int ctrl=tail.getInt(quadCount*8);
                int tints=ctrl&0x7ff;
                if((ctrl&~0x000f07ff)!=0||tints>PagedGeometryCodec.DIRECT_8B_MAX_TINTS)
                    throw new IllegalArgumentException("Invalid direct 8B control word");
                payload+=4L+tints*4L;
                if(payload>data.length)throw new IllegalArgumentException("Truncated direct 8B tint palette");
                if(!ownsData)for(int i=0;i<quadCount;i++){
                    int w0=tail.getInt(i*8),w1=tail.getInt(i*8+4);
                    int tintIdx=((w0>>>25)&127)|((w1>>>29)<<7);
                    if(tintIdx>tints)throw new IllegalArgumentException("Invalid direct 8B tint index");
                }
            }
            if(format==PagedGeometryCodec.INLINE_TINT){
                if(data==null||data.length<16)throw new IllegalArgumentException("Truncated inline tint palette");
                var header=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);int colors=header.getInt(4);
                if(colors<1||colors>8||header.getInt(0)!=4+quadCount*2)throw new IllegalArgumentException("Invalid inline tint palette");
                payload+=16L+colors*4L;
                if(payload>data.length)throw new IllegalArgumentException("Truncated inline tint colors");
                if(!ownsData)for(int i=0;i<quadCount;i++)if((header.getInt(20+i*8)>>>29)>=colors)
                    throw new IllegalArgumentException("Invalid inline tint index");
            }
            if (quadCount <= 0 || bytes <= 0 || (bytes & 63) != 0
                    || rectangle!=((format&3)==1||(format&3)==2)
                    || detailAttributes!=((format&3)==3||(format&12)!=0)
                    || payload > bytes || bytes - payload >= 64
                    || (layerMask & ~3) != 0 || layerMask == 0
                    || !Float.isFinite(centerX) || !Float.isFinite(centerY) || !Float.isFinite(centerZ)
                    || data == null || data.length != bytes)
                throw new IllegalArgumentException("Invalid packed geometry part");
            this.quadCount = quadCount;
            this.bytes = bytes;
            this.rectangle = rectangle;
            this.detailAttributes = detailAttributes;
            this.layerMask = layerMask;
            this.centerX = centerX;
            this.centerY = centerY;
            this.centerZ = centerZ;
            this.data = ownsData?data:data.clone();
            this.format = format;
            this.compressed = false;
            this.materialCount = matCount;
            this.faceOrdered = faceOrdered;
            if(faceGroupsPrecomputed){
                this.opaqueFaceGroups = precomputedFaceGroups;
                this.opaqueFaceGroupsReady = true;
            }
        }
        private Part(Part from,byte[] data,boolean compressed) {
            this.quadCount=from.quadCount;this.bytes=from.bytes;this.rectangle=from.rectangle;
            this.detailAttributes=from.detailAttributes;this.layerMask=from.layerMask;
            this.centerX=from.centerX;this.centerY=from.centerY;this.centerZ=from.centerZ;
            this.format=from.format;this.materialCount=from.materialCount;this.faceOrdered=from.faceOrdered;
            boolean ready=from.opaqueFaceGroupsReady;
            this.opaqueFaceGroups=ready?from.opaqueFaceGroups:null;this.opaqueFaceGroupsReady=ready;
            this.data=data;this.compressed=compressed;
            if(!compressed&&data.length!=bytes)throw new IllegalArgumentException("Invalid expanded geometry length");
        }
        boolean faceOrdered(){return faceOrdered;}
        private Part compact() {
            if(compressed||data.length<4096)return this;
            byte[] encoded=com.github.luben.zstd.Zstd.compress(data,1);
            return encoded.length+64<data.length*3L/4?new Part(this,encoded,true):this;
        }
        private Part expand(){return compressed?new Part(this,com.github.luben.zstd.Zstd.decompress(data,bytes),false):this;}
        public long retainedBytes(){return data.length;}
        public int quadCount(){return quadCount;}
        public int bytes(){return bytes;}
        public boolean rectangle(){return rectangle;}
        public boolean detailAttributes(){return detailAttributes;}
        public int layerMask(){return layerMask;}
        public float centerX(){return centerX;}
        public float centerY(){return centerY;}
        public float centerZ(){return centerZ;}
        /** Cache writers run on a budgeted worker. Uploads must use an expanded geometry. */
        public byte[] data(){return compressed?com.github.luben.zstd.Zstd.decompress(data,bytes):data.clone();}
        public int format(){return format;}
        private void requireExpanded(){if(compressed)throw new IllegalStateException("Expand packed geometry on a budgeted worker before uploading");}
        void copyTo(ByteBuffer target){requireExpanded();target.put(data);}
        /** Cache encoder workers may serialize either form without cloning an expanded part. */
        public void serializeTo(ByteBuffer target){target.put(compressed?com.github.luben.zstd.Zstd.decompress(data,bytes):data);}
        ByteBuffer readOnlyData(){requireExpanded();return ByteBuffer.wrap(data).asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);}
        void warmOpaqueFaceGroups(){
            if(!opaqueFaceGroupsReady&&!compressed){
                opaqueFaceGroups=OpaqueFaceGroups.inspect(this);
                opaqueFaceGroupsReady=true;
            }
        }
        OpaqueFaceGroups opaqueFaceGroups(){
            if(opaqueFaceGroupsReady)return opaqueFaceGroups;
            var inspected=OpaqueFaceGroups.inspect(this);
            opaqueFaceGroups=inspected;
            opaqueFaceGroupsReady=true;
            return inspected;
        }
        public int metadataOffset() { return PagedGeometryCodec.metadataOffset(format); }
        public int stride() { return PagedGeometryCodec.stride(format); }
        public int materialCount() {return materialCount;}
        public int materialOffset(int index) {return format==PagedGeometryCodec.DICTIONARY?16+quadCount*8+index*8:(format==PagedGeometryCodec.INLINE_TINT?16:0)+index*stride()+metadataOffset();}
    }

    /** token = local material ID << 3 | face; encoded layer is the original baked layer. */
    public record Material(int token, int layer) {
        public Material {
            if (token < 0 || token >= 65536 * 8 || layer < 0 || layer > 2)
                throw new IllegalArgumentException("Invalid packed material");
        }
    }

    private final List<Part> parts;
    private final List<Material> usedMaterials;
    private final long bytes;
    private final long retainedBytes;
    private final boolean uploadReady;
    private final PackedGeometry residentForm;
    private final int quads, texturedQuads, detailQuads, cutoutQuads, translucentQuads;

    public PackedGeometry(List<Part> parts, List<Material> usedMaterials, int quads,
                          int texturedQuads, int detailQuads, int cutoutQuads, int translucentQuads) {
        this(parts,usedMaterials,quads,texturedQuads,detailQuads,cutoutQuads,translucentQuads,null);
    }
    private PackedGeometry(List<Part> parts,List<Material> usedMaterials,int quads,
                           int texturedQuads,int detailQuads,int cutoutQuads,int translucentQuads,PackedGeometry residentForm) {
        this.parts = List.copyOf(parts);
        this.usedMaterials = List.copyOf(usedMaterials);
        long totalBytes=0,totalRetained=0,totalQuads=0;boolean ready=true;
        for(int i=0,n=this.parts.size();i<n;i++){
            Part p=this.parts.get(i);
            totalBytes+=p.bytes;totalRetained+=p.retainedBytes();totalQuads+=p.quadCount;
            if(p.compressed)ready=false;
        }
        this.bytes = totalBytes;
        this.retainedBytes=totalRetained;
        this.uploadReady=ready;
        this.residentForm=residentForm;
        this.quads = quads;
        this.texturedQuads = texturedQuads;
        this.detailQuads = detailQuads;
        this.cutoutQuads = cutoutQuads;
        this.translucentQuads = translucentQuads;
        if (quads < 0 || totalQuads != quads
                || texturedQuads < 0 || texturedQuads > quads || detailQuads < 0 || detailQuads > quads
                || cutoutQuads < 0 || translucentQuads < 0 || cutoutQuads + translucentQuads > quads)
            throw new IllegalArgumentException("Packed geometry counts do not match");
    }

    public static PackedGeometry pack(QuadMesh mesh) {
        if(!PagedGeometryCodec.ENABLED){int[] words=mesh.words();return pack(mesh,words,GeometryPlanCache.plan(words,GeometryMode.COMPACT));}
        var view=new QuadView(mesh,null,null);var prep=PagedGeometryCodec.planPreparedScratch(view,GeometryMode.COMPACT.pageBytes);
        try { return pack(view,prep.plan(),prep.hints()); }
        finally { PagedGeometryCodec.trimPlanScratch(); }
    }
    /** Current resource layers overlay immutable source metadata without cloning its geometry. */
    public static PackedGeometry packWithLayers(QuadMesh mesh,int[] layers) {
        if(!PagedGeometryCodec.ENABLED){
            int[] words=mesh.words();
            for(int at=6;at<words.length;at+=8){int token=((words[at]&65535)<<3)|((words[at]>>>24)&7);if((words[at]&65535)!=0)words[at]=(words[at]&~(3<<27))|(layers[token]<<27);}
            return pack(mesh,words,GeometryPlanCache.plan(words,GeometryMode.COMPACT));
        }
        var view=new QuadView(mesh,null,layers);var prep=PagedGeometryCodec.planPreparedScratch(view,GeometryMode.COMPACT.pageBytes);
        try { return pack(view,prep.plan(),prep.hints()); }
        finally { PagedGeometryCodec.trimPlanScratch(); }
    }
    public static boolean backgroundEnabled(){return "compact".equals(System.getProperty("farfield.geometry","compact"));}
    static PackedGeometry pack(QuadMesh mesh,int[] words,GeometryPlanCache.Plan plan){return pack(new QuadView(mesh,words,null),plan,null);}
    private static PackedGeometry pack(QuadView view,GeometryPlanCache.Plan plan,List<Object> hints) {
        QuadMesh mesh=view.mesh;int[] order=plan.order();var plannedParts=plan.parts();
        var parts=new ArrayList<Part>(plannedParts.size());
        int[] faceCounts=new int[6];
        for(int p=0,pn=plannedParts.size();p<pn;p++){
            var planned=plannedParts.get(p);
            byte[] bytes=new byte[planned.bytes()];ByteBuffer out=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            Object hint=hints!=null?hints.get(p):null;
            PagedGeometryCodec.writePart(out,view,planned,order,hint);
            int layerMask=0;
            boolean wantFaces=OpaqueFaceGroups.ENABLED&&planned.rectangle()&&planned.quadCount()>=24;
            boolean faceOrdered=wantFaces;
            int prevFace=0;
            if(wantFaces)java.util.Arrays.fill(faceCounts,0);
            int start=planned.sourceQuad(),end=start+planned.quadCount();
            for(int i=start;i<end;i++){
                int meta=view.metadata(order[i]);
                layerMask|=((meta>>>27)&3)==2?2:1;
                if(wantFaces){
                    int f=(meta>>>24)&7;
                    if(f>=6||++faceCounts[f]>32767)wantFaces=false;
                    else if(f<prevFace)faceOrdered=false;
                    else prevFace=f;
                }
            }
            OpaqueFaceGroups faceGroups=(wantFaces&&layerMask==1)
                    ?new OpaqueFaceGroups(faceCounts[0]|(faceCounts[1]<<15),faceCounts[2]|(faceCounts[3]<<15),faceCounts[4]|(faceCounts[5]<<15))
                    :null;
            float[] center=GeometryEncoder.partCenter(mesh,planned,order);
            parts.add(new Part(planned.quadCount(),planned.bytes(),planned.rectangle(),planned.detailAttributes(),layerMask,center[0],center[1],center[2],bytes,planned.format(),true,faceGroups,true,faceGroups!=null&&faceOrdered));
        }
        int textured=0,detail=0,cutout=0,translucent=0;
        int maxToken=Math.max(8,mesh.materialKeys().length)<<3;
        byte[] seenLayer=new byte[maxToken];
        int[] seenTokens=new int[Math.min(maxToken,Math.max(8,view.count()))];
        int seenCount=0;
        for(int q=0;q<view.count();q++){
            int metadata=view.metadata(q),local=metadata&65535,face=(metadata>>>24)&7,layer=(metadata>>>27)&3;
            if(local!=0){
                textured++;
                int token=(local<<3)|face;
                if(token>=seenLayer.length){
                    seenLayer=java.util.Arrays.copyOf(seenLayer,Math.max(token+1,seenLayer.length*2));
                }
                if(seenLayer[token]==0){
                    if(seenCount==seenTokens.length)seenTokens=java.util.Arrays.copyOf(seenTokens,seenTokens.length*2);
                    seenTokens[seenCount++]=token;
                }
                seenLayer[token]=(byte)(layer+1);
            }
            if((metadata&QuadMesh.DETAIL_FLAG)!=0)detail++;if(layer==1)cutout++;if(layer==2)translucent++;
        }
        var materials=new ArrayList<Material>(seenCount);
        for(int i=0;i<seenCount;i++){
            int token=seenTokens[i];
            materials.add(new Material(token,(seenLayer[token]&255)-1));
        }
        return new PackedGeometry(parts,materials,mesh.quadCount(),textured,detail,cutout,translucent);
    }

    public List<Part> parts() { return parts; }
    /** Lossless resident copy. Only builders/cache workers may call this method. */
    public PackedGeometry compactForResidency() {
        if(residentForm!=null)return residentForm;
        // Oversized artifacts keep their ready bytes: they must not wait forever for an impossible expansion lease.
        if(!uploadReady||bytes*2+65536>MAX_UPLOAD_WORK_BYTES||Boolean.getBoolean("farfield.disablePackedResidency"))return this;
        var compact=new ArrayList<Part>(parts.size());boolean changed=false;
        for(var part:parts){var next=part.compact();compact.add(next);changed|=next!=part;}
        return changed?new PackedGeometry(compact,usedMaterials,quads,texturedQuads,detailQuads,cutoutQuads,translucentQuads):this;
    }
    /** Expanded bytes live only under the renderer's existing encoding lease. No source remeshing. */
    public PackedGeometry prepareForUpload() {
        if(uploadReady){
            for(var part:parts)part.warmOpaqueFaceGroups();
            return this;
        }
        var expanded=new ArrayList<Part>(parts.size());
        for(var part:parts){var next=part.expand();next.warmOpaqueFaceGroups();expanded.add(next);}
        return new PackedGeometry(expanded,usedMaterials,quads,texturedQuads,detailQuads,cutoutQuads,translucentQuads,this);
    }
    /** A worker keeps its ready bytes while publishing only the compact form to the CPU cache. */
    public PackedGeometry prepareWithResidentCopy() {return prepareWithResidentCopy(true);}
    public PackedGeometry prepareWithResidentCopy(boolean compress) {
        if(!uploadReady)return prepareForUpload();
        for(var part:parts)part.warmOpaqueFaceGroups();
        if(!compress)return this;
        var resident=compactForResidency();
        return resident==this?this:new PackedGeometry(parts,usedMaterials,quads,texturedQuads,detailQuads,cutoutQuads,translucentQuads,resident);
    }
    public PackedGeometry residentForm(){return residentForm==null?this:residentForm;}
    public boolean uploadReady(){return uploadReady;}
    public long retainedBytes(){return retainedBytes;}
    public long expansionWorkBytes(){return uploadReady?0:Math.addExact(bytes*2,65536);}
    /** Diagnostic legacy mode must also work with a cache written by the paged renderer. */
    public PackedGeometry forActiveCodec(QuadMesh mesh) {
        return !PagedGeometryCodec.ENABLED && parts.stream().anyMatch(part -> part.format()!=0&&part.format()!=1&&part.format()!=3)
                ? pack(mesh) : this;
    }
    public List<Material> usedMaterials() { return usedMaterials; }
    public long bytes() { return bytes; }
    public int quads() { return quads; }
    public int texturedQuads() { return texturedQuads; }
    public int detailQuads() { return detailQuads; }
    public int cutoutQuads() { return cutoutQuads; }
    public int translucentQuads() { return translucentQuads; }
}
