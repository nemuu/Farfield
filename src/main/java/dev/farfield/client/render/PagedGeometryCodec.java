package dev.farfield.client.render;

import dev.farfield.lod.QuadMesh;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** Byte-exact word streams, with shape and corner attributes independent. */
final class PagedGeometryCodec {
    static final int ABI = 5, FULL = 0, RECT = 1, GRID = 2, LEGACY_DETAIL = 3;
    static final int COLORS = 4, LIGHTS = 8, COLORS_RGB = 32;
    static final boolean COLOR_PACKING = !Boolean.getBoolean("farfield.disableColorPacking");
    static final int DICTIONARY = 18, INLINE_TINT = 66, DIRECT_8B = 82, DIRECT_8B_CELL = 114;
    static final boolean DIRECT_8B_ENABLED = !"false".equalsIgnoreCase(System.getProperty("farfield.direct8bGeometry"));
    static final boolean INLINE_TINT_ENABLED=Boolean.parseBoolean(System.getProperty("farfield.inlineTintGeometry","true"));
    static final boolean DICTIONARY_ENABLED = Boolean.parseBoolean(System.getProperty("farfield.geometryDictionary","true"));
    static final boolean ENABLED = !Boolean.getBoolean("farfield.legacyGeometry");
    static final int DIRECT_8B_MAX_TINTS = 1023;
    private PagedGeometryCodec() {}

    static int stride(int format) {
        if(format==DICTIONARY||format==INLINE_TINT||format==DIRECT_8B||format==DIRECT_8B_CELL)return 8;
        if (format < 0 || (format & ~47)!=0 || (format & 3) == 3 && format != LEGACY_DETAIL
                || (format & COLORS_RGB)!=0 && (format & COLORS)==0)
            throw new IllegalArgumentException("Invalid geometry format: " + format);
        int base = switch(format & 3) {case RECT -> 16; case GRID -> 12; case LEGACY_DETAIL -> 64; default -> 32;};
        return base + colorBytes(format) + ((format & LIGHTS)!=0?4:0);
    }
    static int colorBytes(int format){return (format&COLORS)==0?0:(format&COLORS_RGB)!=0?12:16;}
    static int metadataOffset(int format) {return (format&3)==GRID?4:(format&3)==RECT?8:24;}
    static int baseBytes(int format) {return stride(format & 3);}

    /** Exact rectangle expressed in five five-bit integers and a four-bit fixed-point exponent. */
    static int gridBits(int[] words,int quad) {
        return gridBits(GeometryEncoder.rectangleBits(words,quad,true));
    }
    static int gridBits(long rectangle){
        if(rectangle<0)return -1;
        int exponent=(int)(rectangle>>>50);
        int x=(int)rectangle&1023,y=(int)(rectangle>>>10)&1023,z=(int)(rectangle>>>20)&1023;
        int u=(int)(rectangle>>>30)&1023,v=(int)(rectangle>>>40)&1023;
        if(u<1||v<1)return -1;
        int maxPos=Math.max(Math.max(x,y),z);
        int maxSpan=Math.max(u,v)-1;
        int max=Math.max(maxPos,maxSpan);
        int shift=max<32?0:32-Integer.numberOfLeadingZeros(max)-5;
        if((maxPos>>>shift)>31||((Math.max(u,v)>>>shift)-1)>31)shift++;
        if(((x|y|z|u|v)&((1<<shift)-1))!=0||exponent+shift>15)return -1;
        return (x>>>shift)|((y>>>shift)<<5)|((z>>>shift)<<10)|(((u>>>shift)-1)<<15)|(((v>>>shift)-1)<<20)|((exponent+shift)<<25);
    }
    static int format(QuadMesh mesh,int[] words,int quad) {return format(new QuadView(mesh,words,null),quad);}
    static int format(QuadView view,int quad) {
        if(view.words==null&&!view.mesh.hasCornerAttributes()){
            int sf=view.mesh.compactShapeFormat(quad);
            if(sf>=0)return sf;
        }
        int metadata=view.metadata(quad),result=view.grid(quad)>=0?GRID:view.rectangle(quad)>=0?RECT:FULL;
        if(!view.mesh.hasCornerAttributes())return result;
        boolean sharedAlpha=true;
        for(int corner=0;corner<4;corner++) {
            int color=view.cornerColor(quad,corner),baseColor=view.color(quad);
            if(color!=baseColor)result|=COLORS;
            sharedAlpha&=(color>>>24)==(baseColor>>>24);
            if(view.cornerLight(quad,corner)!=((metadata>>>16)&255))result|=LIGHTS;
        }
        return COLOR_PACKING&&sharedAlpha&&(result&COLORS)!=0?result|COLORS_RGB:result;
    }
    record PreparedPlan(GeometryPlanCache.Plan plan,List<Object> hints){}
    private record DictData(int[] indices,long[] keys,int size){}
    private record Direct8bData(int exponent,int[] colors,int colorCount,int[] quadIndices){}
    private static final int[] EMPTY_INTS=new int[0];
    private static final class PlanScratch {
        int[] order=EMPTY_INTS;
        byte[] formatFlags=new byte[0];
        final int[] counts=new int[64];
        final int[] next=new int[64];
        final int[] inlineColors=new int[8];
        final int[] directColors=new int[DIRECT_8B_MAX_TINTS];
        final int[] directHashKeys=new int[2048];
        final int[] directHashVals=new int[2048];
        final int[] directHashGen=new int[2048];
        int hashGen;
        int[] directQuadIndices=EMPTY_INTS;
        void prepare(int count,boolean reuseOrder){
            if(reuseOrder&&order.length<count)order=new int[count];
            if(formatFlags.length<count)formatFlags=new byte[count];
            java.util.Arrays.fill(counts,0);
        }
        void trimIfOversized(){
            if(order.length>65_536)order=EMPTY_INTS;
            if(formatFlags.length>65_536)formatFlags=new byte[0];
            if(directQuadIndices.length>65_536)directQuadIndices=EMPTY_INTS;
        }
    }
    private static final ThreadLocal<PlanScratch> PLAN_SCRATCH=ThreadLocal.withInitial(PlanScratch::new);
    static void trimPlanScratch(){PLAN_SCRATCH.get().trimIfOversized();}
    static GeometryPlanCache.Plan plan(QuadMesh mesh,int[] words,int maxPartBytes) {return plan(new QuadView(mesh,words,null),maxPartBytes);}
    static GeometryPlanCache.Plan plan(QuadView view,int maxPartBytes) {return planPrepared(view,maxPartBytes,false,false).plan();}
    static PreparedPlan planPrepared(QuadView view,int maxPartBytes) {return planPrepared(view,maxPartBytes,true,false);}
    static PreparedPlan planPreparedScratch(QuadView view,int maxPartBytes) {return planPrepared(view,maxPartBytes,true,true);}
    private static PreparedPlan planPrepared(QuadView view,int maxPartBytes,boolean retainHints,boolean reuseOrder) {
        if(maxPartBytes<64||(maxPartBytes&63)!=0)throw new IllegalArgumentException("Invalid geometry part limit");
        int count=view.count();
        if(count==0)return new PreparedPlan(new GeometryPlanCache.Plan(0L,List.of(),EMPTY_INTS),retainHints?List.of():null);
        PlanScratch scratch=PLAN_SCRATCH.get();
        scratch.prepare(count,reuseOrder);
        int[] order=reuseOrder?scratch.order:new int[count];
        byte[] formatFlags=scratch.formatFlags;
        int[] counts=scratch.counts,next=scratch.next;
        for(int q=0;q<count;q++) {
            int f=format(view,q);
            boolean alpha=((view.metadata(q)>>>27)&3)==2;
            formatFlags[q]=(byte)(f|(alpha?0x80:0));
            if(!alpha)counts[f]++;
        }
        int transparent=0;
        for(int f=0;f<64;f++){next[f]=transparent;transparent+=counts[f];}
        for(int q=0;q<count;q++){int raw=formatFlags[q];order[raw<0?transparent++:next[raw]++]=q;}
        var parts=new ArrayList<GeometryEncoder.PackedPart>();
        var hints=retainHints?new ArrayList<Object>():null;
        long bytes=0;
        for(int first=0;first<count;) {
            int raw=formatFlags[order[first]],f=raw&0x3f,stride=stride(f);
            boolean alpha=raw<0;
            int limit=Math.min(count,first+(maxPartBytes&~63)/stride);
            if(alpha)limit=Math.min(limit,first+QuadMesh.TRANSLUCENT_SORT_THRESHOLD);
            int end=first+1;
            while(end<limit&&formatFlags[order[end]]==raw)end++;
            int quadCount=end-first;
            int size=Math.addExact(quadCount*stride,63)&~63;
            Object hint=null;
            if(INLINE_TINT_ENABLED&&f==GRID){
                int[] colors=inlineColors(view,order,first,end,scratch.inlineColors);
                if(colors!=null){
                    int inlineSize=(16+quadCount*8+colors.length*4+63)&~63;
                    if(inlineSize<size){f=INLINE_TINT;size=inlineSize;if(retainHints)hint=colors;}
                }
            }
            if(DIRECT_8B_ENABLED&&GeometryInstanceHeader.ENABLED&&f==GRID){
                Direct8bData direct=tryPlanDirect8b(view,order,first,end,scratch,retainHints);
                if(direct!=null){
                    int directSize=Math.addExact((quadCount*8+4+direct.colorCount*4+63)&~63,0);
                    if(directSize<=size){f=DIRECT_8B;size=directSize;if(retainHints)hint=direct;}
                }
            }
            if(DICTIONARY_ENABLED&&f==GRID&&quadCount>=64) {
                var attributes=new PartAttributes(view,quadCount);
                int[] indices=retainHints?new int[quadCount]:null;
                for(int i=0;i<quadCount;i++){
                    int idx=attributes.intern(view,order[first+i]);
                    if(indices!=null)indices[i]=idx;
                }
                int dictionarySize=(16+quadCount*8+attributes.size()*8+63)&~63;
                if(dictionarySize+64<=size){
                    f=DICTIONARY;size=dictionarySize;
                    if(retainHints)hint=new DictData(indices,attributes.keysSnapshot(),attributes.size());
                }
            }
            parts.add(new GeometryEncoder.PackedPart(first,quadCount,size,(f&3)==RECT||(f&3)==GRID,
                    (f&(COLORS|LIGHTS))!=0,f));
            if(hints!=null)hints.add(hint);
            bytes+=size;first=end;
        }
        return new PreparedPlan(new GeometryPlanCache.Plan(bytes,List.copyOf(parts),order),hints);
    }
    static long attribute(int[] words,int quad) {
        return Integer.toUnsignedLong(words[quad*8+6])|(Integer.toUnsignedLong(words[quad*8+7])<<32);
    }
    static long attribute(QuadView view,int quad){return Integer.toUnsignedLong(view.metadata(quad))|(Integer.toUnsignedLong(view.color(quad))<<32);}
    static void writePart(ByteBuffer out,QuadMesh mesh,int[] words,GeometryEncoder.PackedPart part,int[] order) {writePart(out,new QuadView(mesh,words,null),part,order,null);}
    static void writePart(ByteBuffer out,QuadView view,GeometryEncoder.PackedPart part,int[] order) {writePart(out,view,part,order,null);}
    static void writePart(ByteBuffer out,QuadView view,GeometryEncoder.PackedPart part,int[] order,Object hint) {
        int start=part.sourceQuad(),count=part.quadCount(),end=start+count;
        if(part.format()==DIRECT_8B){
            Direct8bData direct=hint instanceof Direct8bData cached?cached:tryPlanDirect8b(view,order,start,end,PLAN_SCRATCH.get(),false);
            if(direct==null)throw new IllegalArgumentException("Direct 8B geometry no longer fits");
            int[] tintIndices=direct.quadIndices;
            int targetExp=direct.exponent;
            for(int i=0;i<count;i++){
                int q=order[start+i],tintIdx=tintIndices[i],grid=view.grid(q);
                int qExp=(grid>>>25)&15,grid25;
                if(qExp==targetExp){
                    grid25=grid&0x1ffffff;
                }else{
                    int x=(grid&31)<<qExp,y=((grid>>>5)&31)<<qExp,z=((grid>>>10)&31)<<qExp;
                    int u=(((grid>>>15)&31)+1)<<qExp,v=(((grid>>>20)&31)+1)<<qExp;
                    grid25=(x>>>targetExp)|((y>>>targetExp)<<5)|((z>>>targetExp)<<10)
                            |(((u>>>targetExp)-1)<<15)|(((v>>>targetExp)-1)<<20);
                }
                int w0=grid25|((tintIdx&127)<<25);
                int w1=(view.metadata(q)&0x1fffffff)|((tintIdx>>>7)<<29);
                out.putInt(w0).putInt(w1);
            }
            out.putInt((direct.colorCount&0x7ff)|((targetExp&15)<<16));
            int[] colors=direct.colors;
            for(int i=0;i<direct.colorCount;i++)out.putInt(colors[i]);
            return;
        }
        if(part.format()==INLINE_TINT){
            int[] colors=hint instanceof int[] cached?cached:inlineColors(view,order,start,end);
            if(colors==null)throw new IllegalArgumentException("Inline tint palette no longer fits");
            out.putInt(4+count*2).putInt(colors.length).putLong(0);
            int cLen=colors.length;
            for(int i=start;i<end;i++){
                int quad=order[i],color=view.color(quad),index=0;
                while(index<cLen&&colors[index]!=color)index++;
                out.putInt(view.grid(quad)).putInt(view.metadata(quad)|(index<<29));
            }
            for(int color:colors)out.putInt(color);
            return;
        }
        if(part.format()!=DICTIONARY){for(int i=start;i<end;i++)write(out,view,order[i],part.format());return;}
        if(hint instanceof DictData dict){
            out.putInt(4+count*2).putInt(dict.size).putLong(0);
            int[] indices=dict.indices;
            for(int i=0;i<count;i++)out.putInt(view.grid(order[start+i])).putInt(indices[i]);
            long[] keys=dict.keys;
            for(int i=0;i<dict.size;i++)out.putLong(keys[i]);
            return;
        }
        var dictionary=new PartAttributes(view,count);
        out.putInt(4+count*2).putInt(0).putLong(0);
        for(int i=start;i<end;i++) {
            int q=order[i];
            int index=dictionary.intern(view,q);
            out.putInt(view.grid(q)).putInt(index);
        }
        out.putInt(4,dictionary.size());
        for(int i=0;i<dictionary.size();i++)out.putLong(dictionary.key(i));
    }
    /** Up to eight exact colors fit in the unused top three bits of ordinary grid metadata. */
    private static int[] inlineColors(QuadView view,int[] order,int first,int end){
        return inlineColors(view,order,first,end,PLAN_SCRATCH.get().inlineColors);
    }
    private static int[] inlineColors(QuadView view,int[] order,int first,int end,int[] colors){
        int size=0;
        for(int i=first;i<end;i++){
            int quad=order[i];if((view.metadata(quad)&0xe0000000)!=0)return null;
            int color=view.color(quad),index=0;
            while(index<size&&colors[index]!=color)index++;
            if(index==size){if(size==8)return null;colors[size++]=color;}
        }
        return java.util.Arrays.copyOf(colors,size);
    }
    /** Repeated source IDs bypass hashing; unique compact attributes skip AttributeDictionary completely. */
    private static final class PartAttributes {
        final int[] remap;
        final AttributeDictionary dictionary;
        final long[] directKeys;
        int directSize;
        PartAttributes(QuadView view,int count){
            int attributes=view.attributeCount();
            boolean bounded=attributes>0&&attributes<=Math.max(256,count*4);
            remap=bounded?new int[attributes]:null;
            if(remap!=null)java.util.Arrays.fill(remap,-1);
            boolean direct=bounded&&view.words==null&&view.layers==null&&view.mesh.hasUniqueCompactAttributes();
            if(direct){
                directKeys=new long[Math.min(attributes,count)];
                dictionary=null;
            }else{
                directKeys=null;
                dictionary=new AttributeDictionary(count);
            }
        }
        int intern(QuadView view,int quad){
            int source=remap==null?-1:view.attributeId(quad);
            if(directKeys!=null){
                int value=remap[source];
                if(value<0){
                    value=directSize++;
                    remap[source]=value;
                    directKeys[value]=view.mesh.compactAttribute(source);
                }
                return value;
            }
            if(source<0)return dictionary.intern(attribute(view,quad));
            int value=remap[source];
            if(value<0)remap[source]=value=dictionary.intern(attribute(view,quad));
            return value;
        }
        int size(){return directKeys!=null?directSize:dictionary.size();}
        long key(int index){return directKeys!=null?directKeys[index]:dictionary.key(index);}
        long[] keysSnapshot(){
            if(directKeys!=null)return directKeys;
            int n=dictionary.size();long[] out=new long[n];for(int i=0;i<n;i++)out[i]=dictionary.key(i);return out;
        }
    }
    private static Direct8bData tryPlanDirect8b(QuadView view,int[] order,int first,int end,PlanScratch scratch,boolean copyIndices){
        int count=end-first;
        if(count<=0||count>524_286)return null;
        if(scratch.directQuadIndices.length<count)scratch.directQuadIndices=new int[count];
        int[] indices=copyIndices?new int[count]:scratch.directQuadIndices;
        int[] hashKeys=scratch.directHashKeys,hashVals=scratch.directHashVals,hashGens=scratch.directHashGen,colors=scratch.directColors;
        int gen=++scratch.hashGen;
        if(gen==0){java.util.Arrays.fill(hashGens,0);gen=++scratch.hashGen;}
        int mask=hashKeys.length-1,colorCount=0,orAll=0,maxPos=0,maxSpan=0;
        for(int i=0;i<count;i++){
            int q=order[first+i],meta=view.metadata(q),grid=view.grid(q);
            if((meta&0xe0000000)!=0||grid<0)return null;
            int qExp=(grid>>>25)&15;
            int x=(grid&31)<<qExp,y=((grid>>>5)&31)<<qExp,z=((grid>>>10)&31)<<qExp;
            int u=(((grid>>>15)&31)+1)<<qExp,v=(((grid>>>20)&31)+1)<<qExp;
            orAll|=x|y|z|u|v;
            int qp=Math.max(x,Math.max(y,z)),qs=Math.max(u,v);
            if(qp>maxPos)maxPos=qp;
            if(qs>maxSpan)maxSpan=qs;
            int color=view.color(q);
            if(color==-1){indices[i]=0;continue;}
            int slot=(color*0x9e3779b9)&mask;
            while(true){
                if(hashGens[slot]!=gen){
                    if(colorCount>=DIRECT_8B_MAX_TINTS)return null;
                    int idx=++colorCount;
                    colors[idx-1]=color;hashKeys[slot]=color;hashVals[slot]=idx;hashGens[slot]=gen;indices[i]=idx;
                    break;
                }
                if(hashKeys[slot]==color){indices[i]=hashVals[slot];break;}
                slot=(slot+1)&mask;
            }
        }
        int maxExp=orAll==0?15:Math.min(15,Integer.numberOfTrailingZeros(orAll));
        int minExp=0;
        while(minExp<=maxExp&&((maxPos>>>minExp)>31||(maxSpan>>>minExp)>32))minExp++;
        if(minExp>maxExp)return null;
        return new Direct8bData(minExp,java.util.Arrays.copyOf(colors,colorCount),colorCount,indices);
    }

    static void write(ByteBuffer out,QuadMesh mesh,int[] words,int quad,int format) {write(out,new QuadView(mesh,words,null),quad,format);}
    static void write(ByteBuffer out,QuadView view,int quad,int format) {
        if(format==DICTIONARY||format==INLINE_TINT||format==DIRECT_8B||format==DIRECT_8B_CELL)throw new IllegalArgumentException("Palette geometry requires a complete part");
        int base=quad*8,kind=format&3;
        if(kind==LEGACY_DETAIL){
            for(int w=0;w<8;w++)out.putInt(view.word(quad,w));
            if((view.metadata(quad)&(QuadMesh.DETAIL_FLAG|QuadMesh.COARSE_LIGHT_FLAG))!=0){
                for(int c=0;c<4;c++)out.putInt(view.cornerColor(quad,c));
                int lights=0;for(int c=0;c<4;c++)lights|=view.cornerLight(quad,c)<<(c*8);
                out.putInt(lights).putInt(0).putInt(0).putInt(0);
            }
            return;
        }
        if(kind==GRID)out.putInt(view.grid(quad));
        else if(kind==RECT){long r=view.rectangle(quad);out.putInt((int)r).putInt((int)(r>>>32));}
        else for(int word=0;word<6;word++)out.putInt(view.word(quad,word));
        out.putInt(view.metadata(quad)).putInt(view.color(quad));
        if((format&COLORS_RGB)!=0){
            int a=view.cornerColor(quad,0)&0xffffff,b=view.cornerColor(quad,1)&0xffffff;
            int c=view.cornerColor(quad,2)&0xffffff,d=view.cornerColor(quad,3)&0xffffff;
            out.putInt(a|(b<<24)).putInt((b>>>8)|(c<<16)).putInt((c>>>16)|(d<<8));
        }else if((format&COLORS)!=0)for(int corner=0;corner<4;corner++)out.putInt(view.cornerColor(quad,corner));
        if((format&LIGHTS)!=0){int lights=0;for(int c=0;c<4;c++)lights|=view.cornerLight(quad,c)<<(c*8);out.putInt(lights);}
    }
    static int color(ByteBuffer data,int offset,int format,int corner){
        int baseColor=data.getInt(offset+metadataOffset(format)+4);
        if((format&COLORS)==0)return baseColor;
        int at=offset+baseBytes(format);
        if((format&COLORS_RGB)==0)return data.getInt(at+corner*4);
        int bit=corner*24,word=bit>>>5,shift=bit&31,rgb=data.getInt(at+word*4)>>>shift;
        if(shift>8)rgb|=data.getInt(at+(word+1)*4)<<(32-shift);
        return (baseColor&0xff000000)|(rgb&0xffffff);
    }
    /** Reference decoder used by ABI, bounds and shader readback tests. */
    static float position(ByteBuffer data,int offset,int format,int face,int corner,int axis) {
        int kind=format&3;
        if(kind==GRID||kind==RECT) {
            long r;
            if(kind==GRID) {
                int bits=data.getInt(offset);
                r=(long)(bits&31)|((long)((bits>>>5)&31)<<10)|((long)((bits>>>10)&31)<<20)
                        |((long)(((bits>>>15)&31)+1)<<30)|((long)(((bits>>>20)&31)+1)<<40)|((long)((bits>>>25)&15)<<50);
            } else r=Integer.toUnsignedLong(data.getInt(offset))|((long)data.getInt(offset+4)<<32);
            return GeometryEncoder.rectanglePosition(r,face,corner,axis);
        }
        int[] words=new int[8];for(int i=0;i<8;i++)words[i]=data.getInt(offset+i*4);
        return GeometryEncoder.position(words,0,corner,axis);
    }
    static float direct8bPosition(ByteBuffer data,int quadCount,int quad,int face,int corner,int axis) {
        int exponent=(data.getInt(quadCount*8)>>>16)&15;
        int gridBits=(data.getInt(quad*8)&0x1ffffff)|(exponent<<25);
        long r=(long)(gridBits&31)|((long)((gridBits>>>5)&31)<<10)|((long)((gridBits>>>10)&31)<<20)
                |((long)(((gridBits>>>15)&31)+1)<<30)|((long)(((gridBits>>>20)&31)+1)<<40)|((long)exponent<<50);
        return GeometryEncoder.rectanglePosition(r,face,corner,axis);
    }
    static int direct8bColor(ByteBuffer data,int quadCount,int quad) {
        int w0=data.getInt(quad*8),w1=data.getInt(quad*8+4);
        int tintIdx=((w0>>>25)&127)|((w1>>>29)<<7);
        return tintIdx==0?-1:data.getInt(quadCount*8+4+(tintIdx-1)*4);
    }
}
