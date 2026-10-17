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
        public Part(int quadCount,int bytes,boolean rectangle,boolean detailAttributes,int layerMask,float centerX,float centerY,float centerZ,byte[] data) {
            this(quadCount,bytes,rectangle,detailAttributes,layerMask,centerX,centerY,centerZ,data,rectangle?1:detailAttributes?3:0);
        }
        public Part(int quadCount, int bytes, boolean rectangle, boolean detailAttributes, int layerMask, float centerX, float centerY, float centerZ, byte[] data, int format) {this(quadCount, bytes, rectangle, detailAttributes, layerMask, centerX, centerY, centerZ, data, format,false);}
        private Part(int quadCount, int bytes, boolean rectangle, boolean detailAttributes, int layerMask, float centerX, float centerY, float centerZ, byte[] data, int format,boolean ownsData) {
            int stride = PagedGeometryCodec.stride(format);
            long payload=(long)quadCount*stride;
            if(format==PagedGeometryCodec.DICTIONARY){
                if(data==null||data.length<16)throw new IllegalArgumentException("Truncated geometry dictionary");
                var header=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
                int entries=header.getInt(4);
                if(entries<=0||entries>quadCount||header.getInt(0)!=4+quadCount*2)
                    throw new IllegalArgumentException("Invalid geometry dictionary");
                payload+=16L+entries*8L;
                if(payload>data.length)throw new IllegalArgumentException("Truncated geometry dictionary entries");
                for(int i=0;i<quadCount;i++)if(Integer.compareUnsigned(header.getInt(20+i*8),entries)>=0)
                    throw new IllegalArgumentException("Invalid geometry dictionary index");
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
            this.materialCount = format==PagedGeometryCodec.DICTIONARY?ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getInt(4):quadCount;
        }
        private Part(Part from,byte[] data,boolean compressed) {
            this.quadCount=from.quadCount;this.bytes=from.bytes;this.rectangle=from.rectangle;
            this.detailAttributes=from.detailAttributes;this.layerMask=from.layerMask;
            this.centerX=from.centerX;this.centerY=from.centerY;this.centerZ=from.centerZ;
            this.format=from.format;this.materialCount=from.materialCount;this.data=data;this.compressed=compressed;
            if(!compressed&&data.length!=bytes)throw new IllegalArgumentException("Invalid expanded geometry length");
        }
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
        ByteBuffer readOnlyData(){requireExpanded();return ByteBuffer.wrap(data).asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);}
        public int metadataOffset() { return PagedGeometryCodec.metadataOffset(format); }
        public int stride() { return PagedGeometryCodec.stride(format); }
        public int materialCount() {return materialCount;}
        public int materialOffset(int index) {return format==PagedGeometryCodec.DICTIONARY?16+quadCount*8+index*8:index*stride()+metadataOffset();}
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
        this.bytes = this.parts.stream().mapToLong(Part::bytes).sum();
        this.retainedBytes=this.parts.stream().mapToLong(Part::retainedBytes).sum();
        this.uploadReady=this.parts.stream().noneMatch(part->part.compressed);
        this.residentForm=residentForm;
        this.quads = quads;
        this.texturedQuads = texturedQuads;
        this.detailQuads = detailQuads;
        this.cutoutQuads = cutoutQuads;
        this.translucentQuads = translucentQuads;
        if (quads < 0 || this.parts.stream().mapToLong(Part::quadCount).sum() != quads
                || texturedQuads < 0 || texturedQuads > quads || detailQuads < 0 || detailQuads > quads
                || cutoutQuads < 0 || translucentQuads < 0 || cutoutQuads + translucentQuads > quads)
            throw new IllegalArgumentException("Packed geometry counts do not match");
    }

    public static PackedGeometry pack(QuadMesh mesh) {
        int[] words = mesh.words();
        var plan = PagedGeometryCodec.ENABLED?PagedGeometryCodec.plan(mesh,words,GeometryMode.COMPACT.pageBytes)
                :GeometryPlanCache.plan(words, GeometryMode.COMPACT);
        return pack(mesh,words,plan);
    }
    /** Current-session layer classification copied by the render owner; IDs stay local. */
    public static PackedGeometry packWithLayers(QuadMesh mesh,int[] layers) {
        int[] words=mesh.words();
        for(int at=6;at<words.length;at+=8) {
            int token=((words[at]&65535)<<3)|((words[at]>>>24)&7);
            if((words[at]&65535)!=0)words[at]=(words[at]&~(3<<27))|(layers[token]<<27);
        }
        var plan=PagedGeometryCodec.ENABLED?PagedGeometryCodec.plan(mesh,words,GeometryMode.COMPACT.pageBytes)
                :GeometryPlanCache.plan(words,GeometryMode.COMPACT);
        return pack(mesh,words,plan);
    }
    public static boolean backgroundEnabled(){return "compact".equals(System.getProperty("farfield.geometry","compact"));}
    static PackedGeometry pack(QuadMesh mesh,int[] words,GeometryPlanCache.Plan plan) {
        int[] order = plan.order();
        var parts = new ArrayList<Part>(plan.parts().size());
        for (var planned : plan.parts()) {
            byte[] bytes = new byte[planned.bytes()];
            ByteBuffer out = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            PagedGeometryCodec.writePart(out,mesh,words,planned,order);
            int[] maskOrder = order;
            int layerMask = GeometryEncoder.layerMask(words, maskOrder, planned.sourceQuad(), planned.quadCount());
            float[] center = GeometryEncoder.partCenter(mesh, planned, order);
            parts.add(new Part(planned.quadCount(), planned.bytes(), planned.rectangle(),
                    planned.detailAttributes(), layerMask, center[0], center[1], center[2], bytes,planned.format(),true));
        }
        int textured = 0, detail = 0, cutout = 0, translucent = 0;
        Map<Integer,Integer> used = new HashMap<>();
        for (int i = 6; i < words.length; i += QuadMesh.WORDS_PER_QUAD) {
            int metadata = words[i], local = metadata & 65535, face = (metadata >>> 24) & 7;
            int layer = (metadata >>> 27) & 3;
            if (local != 0) { textured++; used.put((local << 3) | face, layer); }
            if ((metadata & QuadMesh.DETAIL_FLAG) != 0) detail++;
            if (layer == 1) cutout++;
            if (layer == 2) translucent++;
        }
        var materials = used.entrySet().stream().map(entry -> new Material(entry.getKey(), entry.getValue())).toList();
        return new PackedGeometry(parts, materials, mesh.quadCount(), textured, detail, cutout, translucent);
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
        if(uploadReady)return this;
        var expanded=new ArrayList<Part>(parts.size());for(var part:parts)expanded.add(part.expand());
        return new PackedGeometry(expanded,usedMaterials,quads,texturedQuads,detailQuads,cutoutQuads,translucentQuads,this);
    }
    /** A worker keeps its ready bytes while publishing only the compact form to the CPU cache. */
    public PackedGeometry prepareWithResidentCopy() {
        if(!uploadReady)return prepareForUpload();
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
