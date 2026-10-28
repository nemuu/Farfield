package dev.farfield.client.render;

import java.nio.ByteBuffer;

/** Six 15-bit face counts occupy otherwise constant words in a paged GPU candidate. */
record OpaqueFaceGroups(int first,int second,int third) {
    static final boolean ENABLED=!"false".equalsIgnoreCase(System.getProperty("farfield.opaqueFaceGroups"));
    static final int HEADER_BYTES=16,TAG=0x80000000;
    int count(int face){return ((face<2?first:face<4?second:third)>>>((face&1)*15))&32767;}
    static OpaqueFaceGroups inspect(PackedGeometry.Part part){
        if(!ENABLED||!part.rectangle()||part.layerMask()!=1||part.quadCount()<24)return null;
        var data=part.readOnlyData();int[] counts=new int[6];
        for(int q=0;q<part.quadCount();q++){
            int face=face(data,part.format(),part.quadCount(),q);
            if(face>=6||++counts[face]>32767)return null;
        }
        return new OpaqueFaceGroups(counts[0]|(counts[1]<<15),counts[2]|(counts[3]<<15),counts[4]|(counts[5]<<15));
    }
    private static int base(int format){return format==18||format==66?16:0;}
    static int face(ByteBuffer data,int format,int quads,int q){
        int metadata=format==18?data.getInt(16+quads*8+data.getInt(20+q*8)*8)
                :data.getInt(base(format)+q*PagedGeometryCodec.stride(format)+PagedGeometryCodec.metadataOffset(format));
        return (metadata>>>24)&7;
    }
    void reorder(ByteBuffer data,int format,int quads){
        int[] next=new int[6],end=new int[6];int start=0;
        for(int f=0;f<6;f++){next[f]=start;start+=count(f);end[f]=start;}
        int stride=PagedGeometryCodec.stride(format),base=base(format);
        for(int f=0;f<6;f++)while(next[f]<end[f]){
            int q=next[f],actual=face(data,format,quads,q);
            if(actual==f){next[f]++;continue;}
            int other=next[actual]++;
            for(int word=0;word<stride;word+=4){int a=base+q*stride+word,b=base+other*stride+word,value=data.getInt(a);data.putInt(a,data.getInt(b));data.putInt(b,value);}
        }
    }
    int visibleQuads(int mask){int n=0;for(int f=0;f<6;f++)if((mask&(1<<f))!=0)n+=count(f);return n;}
    int originalQuad(int visible,int mask){
        int base=0;for(int f=0;f<6;f++){int n=count(f);if((mask&(1<<f))!=0){if(visible<n)return base+visible;visible-=n;}base+=n;}
        throw new IndexOutOfBoundsException();
    }
}
