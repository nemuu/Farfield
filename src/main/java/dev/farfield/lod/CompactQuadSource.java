package dev.farfield.lod;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Eight-byte ordered records, shared attributes, and exact sparse rectangle/native spills. */
final class CompactQuadSource {
    private static final int MAGIC=0x43515331, HEADER=32, RECT=1<<30, FULL=1<<31, INDEX=0x3fffffff;
    private static final int[][] CORNERS={{0,4,6,2},{4,0,2,6},{4,0,1,5},{0,4,5,1},{1,0,2,3},{0,1,3,2}};
    final int[] records,lights,generic,corners;
    final long[] attributes,rectangles;
    final boolean hasCorners,fillNormals;
    CompactQuadSource(int[] records,long[] attributes,int[] lights,long[] rectangles,int[] generic,int[] corners,boolean hasCorners,boolean fillNormals){
        this.records=records;this.attributes=attributes;this.lights=lights;this.rectangles=rectangles;
        this.generic=generic;this.corners=corners;this.hasCorners=hasCorners;this.fillNormals=fillNormals;
    }
    int count(){return records.length/2;}
    int bytes(){return records.length*4+attributes.length*8+lights.length*4+rectangles.length*8+generic.length*4+corners.length*4;}
    int metadata(int q){int token=records[q*2];return token<0?generic[(token&INDEX)*8+6]:(int)attributes[records[q*2+1]];}
    int color(int q){int token=records[q*2];return token<0?generic[(token&INDEX)*8+7]:(int)(attributes[records[q*2+1]]>>>32);}
    int grid(int q){int token=records[q*2];return (token&(RECT|FULL))==0?token:-1;}
    int shapeFormat(int q){int token=records[q*2];return token<0?0:(token&RECT)!=0?1:2;}
    boolean hasUniqueAttributes(){return lights.length==0;}
    long compactAttribute(int id){return attributes[id];}
    long rectangle(int q){
        int token=records[q*2];return token<0?-1:(token&RECT)!=0?rectangles[token&INDEX]:fromGrid(token);
    }
    static int fastGrid(int x,int y,int z,int u,int v){
        int maxPos=Math.max(Math.max(x,y),z),maxSpan=Math.max(u,v),max=Math.max(maxPos,maxSpan-1);
        int shift=max<32?0:27-Integer.numberOfLeadingZeros(max);
        if((maxPos>>>shift)>31||((maxSpan>>>shift)-1)>31)shift++;
        if(shift>15||((x|y|z|u|v)&((1<<shift)-1))!=0)return -1;
        return (x>>>shift)|((y>>>shift)<<5)|((z>>>shift)<<10)|(((u>>>shift)-1)<<15)|(((v>>>shift)-1)<<20)|(shift<<25);
    }
    QuadMesh.Bounds measureBounds(){
        int n=count();
        if(n==0)return new QuadMesh.Bounds(0,0,0,0,0,0);
        int nx=Integer.MAX_VALUE,ny=Integer.MAX_VALUE,nz=Integer.MAX_VALUE;
        int xx=Integer.MIN_VALUE,xy=Integer.MIN_VALUE,xz=Integer.MIN_VALUE;
        float[] fb=null;
        for(int q=0;q<n;q++){
            int token=records[q*2];
            if((token&(RECT|FULL))==0){
                int exp=(token>>>25)&15;
                int x0=(token&31)<<exp,y0=((token>>>5)&31)<<exp,z0=((token>>>10)&31)<<exp;
                int u=(((token>>>15)&31)+1)<<exp,v=(((token>>>20)&31)+1)<<exp;
                int axis=(((int)attributes[records[q*2+1]]>>>24)&7)>>>1;
                int x1=x0+(axis==1?v:axis==2?u:0);
                int y1=y0+(axis==0?u:axis==2?v:0);
                int z1=z0+(axis==0?v:axis==1?u:0);
                if(x0<nx)nx=x0;if(x1>xx)xx=x1;
                if(y0<ny)ny=y0;if(y1>xy)xy=y1;
                if(z0<nz)nz=z0;if(z1>xz)xz=z1;
            }else if(token>=0){
                long r=rectangles[token&INDEX];
                int exp=(int)(r>>>50);
                int x0=((int)r&1023)<<exp,y0=((int)(r>>>10)&1023)<<exp,z0=((int)(r>>>20)&1023)<<exp;
                int u=((int)(r>>>30)&1023)<<exp,v=((int)(r>>>40)&1023)<<exp;
                int axis=(((int)attributes[records[q*2+1]]>>>24)&7)>>>1;
                int x1=x0+(axis==1?v:axis==2?u:0);
                int y1=y0+(axis==0?u:axis==2?v:0);
                int z1=z0+(axis==0?v:axis==1?u:0);
                if(x0<nx)nx=x0;if(x1>xx)xx=x1;
                if(y0<ny)ny=y0;if(y1>xy)xy=y1;
                if(z0<nz)nz=z0;if(z1>xz)xz=z1;
            }else{
                if(fb==null)fb=new float[]{Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,Float.NEGATIVE_INFINITY,Float.NEGATIVE_INFINITY,Float.NEGATIVE_INFINITY};
                for(int c=0;c<4;c++)for(int a=0;a<3;a++){float val=position(q,c,a);fb[a]=Math.min(fb[a],val);fb[a+3]=Math.max(fb[a+3],val);}
            }
        }
        if(fb==null)return new QuadMesh.Bounds(nx/16f,ny/16f,nz/16f,xx/16f,xy/16f,xz/16f);
        if(xx>=0){
            fb[0]=Math.min(fb[0],nx/16f);fb[1]=Math.min(fb[1],ny/16f);fb[2]=Math.min(fb[2],nz/16f);
            fb[3]=Math.max(fb[3],xx/16f);fb[4]=Math.max(fb[4],xy/16f);fb[5]=Math.max(fb[5],xz/16f);
        }
        return new QuadMesh.Bounds(fb[0],fb[1],fb[2],fb[3],fb[4],fb[5]);
    }
    float[] partCenter(int sourceQuad,int quadCount,int[] order){
        int nx=Integer.MAX_VALUE,ny=Integer.MAX_VALUE,nz=Integer.MAX_VALUE;
        int xx=Integer.MIN_VALUE,xy=Integer.MIN_VALUE,xz=Integer.MIN_VALUE;
        float[] fb=null;
        int end=sourceQuad+quadCount;
        for(int i=sourceQuad;i<end;i++){
            int q=order==null?i:order[i];
            int token=records[q*2];
            if((token&(RECT|FULL))==0){
                int exp=(token>>>25)&15;
                int x0=(token&31)<<exp,y0=((token>>>5)&31)<<exp,z0=((token>>>10)&31)<<exp;
                int u=(((token>>>15)&31)+1)<<exp,v=(((token>>>20)&31)+1)<<exp;
                int axis=(((int)attributes[records[q*2+1]]>>>24)&7)>>>1;
                int x1=x0+(axis==1?v:axis==2?u:0);
                int y1=y0+(axis==0?u:axis==2?v:0);
                int z1=z0+(axis==0?v:axis==1?u:0);
                if(x0<nx)nx=x0;if(x1>xx)xx=x1;
                if(y0<ny)ny=y0;if(y1>xy)xy=y1;
                if(z0<nz)nz=z0;if(z1>xz)xz=z1;
            }else if(token>=0){
                long r=rectangles[token&INDEX];
                int exp=(int)(r>>>50);
                int x0=((int)r&1023)<<exp,y0=((int)(r>>>10)&1023)<<exp,z0=((int)(r>>>20)&1023)<<exp;
                int u=((int)(r>>>30)&1023)<<exp,v=((int)(r>>>40)&1023)<<exp;
                int axis=(((int)attributes[records[q*2+1]]>>>24)&7)>>>1;
                int x1=x0+(axis==1?v:axis==2?u:0);
                int y1=y0+(axis==0?u:axis==2?v:0);
                int z1=z0+(axis==0?v:axis==1?u:0);
                if(x0<nx)nx=x0;if(x1>xx)xx=x1;
                if(y0<ny)ny=y0;if(y1>xy)xy=y1;
                if(z0<nz)nz=z0;if(z1>xz)xz=z1;
            }else{
                if(fb==null)fb=new float[]{Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,Float.NEGATIVE_INFINITY,Float.NEGATIVE_INFINITY,Float.NEGATIVE_INFINITY};
                for(int c=0;c<4;c++)for(int a=0;a<3;a++){float val=position(q,c,a);fb[a]=Math.min(fb[a],val);fb[a+3]=Math.max(fb[a+3],val);}
            }
        }
        if(fb==null){
            if(xx<0)return new float[]{Float.NaN,Float.NaN,Float.NaN};
            return new float[]{(nx/16f+xx/16f)*.5f,(ny/16f+xy/16f)*.5f,(nz/16f+xz/16f)*.5f};
        }
        if(xx>=0){
            fb[0]=Math.min(fb[0],nx/16f);fb[1]=Math.min(fb[1],ny/16f);fb[2]=Math.min(fb[2],nz/16f);
            fb[3]=Math.max(fb[3],xx/16f);fb[4]=Math.max(fb[4],xy/16f);fb[5]=Math.max(fb[5],xz/16f);
        }
        return new float[]{(fb[0]+fb[3])*.5f,(fb[1]+fb[4])*.5f,(fb[2]+fb[5])*.5f};
    }
    static long fromGrid(int bits){
        return (long)(bits&31)|((long)((bits>>>5)&31)<<10)|((long)((bits>>>10)&31)<<20)
                |((long)(((bits>>>15)&31)+1)<<30)|((long)(((bits>>>20)&31)+1)<<40)|((long)((bits>>>25)&15)<<50);
    }
    static int grid(long r){
        int x=(int)r&1023,y=(int)(r>>>10)&1023,z=(int)(r>>>20)&1023,u=(int)(r>>>30)&1023,v=(int)(r>>>40)&1023;
        if(u<1||v<1)return -1;
        int maxPos=Math.max(Math.max(x,y),z),max=Math.max(maxPos,Math.max(u,v)-1),shift=max<32?0:32-Integer.numberOfLeadingZeros(max)-5;
        if((maxPos>>>shift)>31||((Math.max(u,v)>>>shift)-1)>31)shift++;
        int exponent=(int)(r>>>50);
        if(((x|y|z|u|v)&((1<<shift)-1))!=0||exponent+shift>15)return -1;
        return (x>>>shift)|((y>>>shift)<<5)|((z>>>shift)<<10)|(((u>>>shift)-1)<<15)|(((v>>>shift)-1)<<20)|((exponent+shift)<<25);
    }
    static long rectangle(int x,int y,int z,int u,int v){
        if(x<0||y<0||z<0||u<=0||v<=0||x>65535||y>65535||z>65535||u>65535||v>65535)return -1;
        int max=Math.max(Math.max(Math.max(x,y),z),Math.max(u,v)),shift=max<=1023?0:32-Integer.numberOfLeadingZeros(max)-10;
        if(((x|y|z|u|v)&((1<<shift)-1))!=0)return -1;
        return (long)(x>>>shift)|((long)(y>>>shift)<<10)|((long)(z>>>shift)<<20)|((long)(u>>>shift)<<30)|((long)(v>>>shift)<<40)|((long)shift<<50);
    }
    static int fixed(long r,int face,int corner,int axis){
        int normal=face/2,extent=axis==(normal+1)%3?(int)(r>>>30)&1023:axis==(normal+2)%3?(int)(r>>>40)&1023:0;
        return (((int)(r>>>(axis*10))&1023)+((CORNERS[face][corner]>>>axis)&1)*extent)<<(int)(r>>>50);
    }
    void copyWords(int q,int[] target,int at){
        int token=records[q*2];if(token<0){System.arraycopy(generic,(token&INDEX)*8,target,at,8);return;}
        long rect=rectangle(q);int meta=metadata(q),face=(meta>>>24)&7;
        for(int c=0;c<4;c++){
            int x=fixed(rect,face,c,0),y=fixed(rect,face,c,1),z=fixed(rect,face,c,2),to=at+c*3/2;
            if((c&1)==0){target[to]=x|(y<<16);target[to+1]=z;}else{target[to]|=x<<16;target[to+1]=y|(z<<16);}
        }
        target[at+6]=meta;target[at+7]=color(q);
    }
    void includeBounds(int q,float[] bounds){
        long rect=rectangle(q);
        if(rect>=0){
            int axis=((metadata(q)>>>24)&7)/2,exponent=(int)(rect>>>50);
            for(int a=0;a<3;a++){
                int min=(int)(rect>>>(a*10))&1023,extent=a==(axis+1)%3?(int)(rect>>>30)&1023:a==(axis+2)%3?(int)(rect>>>40)&1023:0;
                bounds[a]=Math.min(bounds[a],(min<<exponent)/16f);bounds[a+3]=Math.max(bounds[a+3],((min+extent)<<exponent)/16f);
            }
        }else for(int c=0;c<4;c++)for(int a=0;a<3;a++){float v=position(q,c,a);bounds[a]=Math.min(bounds[a],v);bounds[a+3]=Math.max(bounds[a+3],v);}
    }
    int word(int q,int word){
        int token=records[q*2];
        if(token<0)return generic[(token&INDEX)*8+word];
        if(word==6)return metadata(q);if(word==7)return color(q);
        long r=rectangle(q);int face=(metadata(q)>>>24)&7,a=word*2,b=a+1;
        return fixed(r,face,a/3,a%3)|(fixed(r,face,b/3,b%3)<<16);
    }
    float position(int q,int corner,int axis){
        int token=records[q*2];
        if(token>=0)return fixed(rectangle(q),(metadata(q)>>>24)&7,corner,axis)/16f;
        int at=(token&INDEX)*8;
        if((generic[at+6]&QuadMesh.DETAIL_FLAG)!=0){
            int base=axis==0?(short)generic[at]:axis==1?(short)(generic[at]>>>16):(short)generic[at+1];
            return base+((generic[at+2+corner]>>>(axis*10))&1023)/512f-.5f;
        }
        int component=corner*3+axis;return ((generic[at+component/2]>>>((component&1)*16))&65535)/16f;
    }
    int cornerColor(int q,int corner){
        int token=records[q*2];
        return token<0&&hasCorners&&(metadata(q)&QuadMesh.DETAIL_FLAG)!=0?corners[(token&INDEX)*5+corner]:color(q);
    }
    int cornerLight(int q,int corner){
        int token=records[q*2],meta=metadata(q);
        if(!hasCorners||(meta&(QuadMesh.DETAIL_FLAG|QuadMesh.COARSE_LIGHT_FLAG))==0)return (meta>>>16)&255;
        int value=token<0?corners[(token&INDEX)*5+4]:lights[records[q*2+1]];
        return (value>>>(corner*8))&255;
    }
    int physicalCorner(int q,int word){
        int token=records[q*2],meta=metadata(q);
        if(token<0){
            if((meta&(QuadMesh.DETAIL_FLAG|QuadMesh.COARSE_LIGHT_FLAG))==0){
                if(fillNormals)return word<4?color(q):((meta>>>16)&255)*0x01010101;
                if(records[q*2+1]==-1)return 0;
            }
            return corners[(token&INDEX)*5+word];
        }
        if((meta&QuadMesh.COARSE_LIGHT_FLAG)!=0)return word<4?color(q):lights[records[q*2+1]];
        return !fillNormals?0:word<4?color(q):((meta>>>16)&255)*0x01010101;
    }
    CompactQuadSource reorder(int[] order){
        int[] next=new int[records.length];
        for(int q=0;q<order.length;q++){next[q*2]=records[order[q]*2];next[q*2+1]=records[order[q]*2+1];}
        return new CompactQuadSource(next,attributes,lights,rectangles,generic,corners,hasCorners,fillNormals);
    }
    byte[] encode(){
        long length=HEADER+(long)bytes();if(length>64L*1024*1024)throw new IllegalArgumentException("Compact mesh exceeds encoding bound");
        var out=ByteBuffer.allocate((int)length);
        out.putInt(MAGIC).putInt(count()).putInt(attributes.length).putInt(lights.length).putInt(rectangles.length).putInt(generic.length/8)
                .putInt((hasCorners?1:0)|(fillNormals?2:0)).putInt(corners.length);
        for(int v:records)out.putInt(v);for(long v:attributes)out.putLong(v);for(int v:lights)out.putInt(v);
        for(long v:rectangles)out.putLong(v);for(int v:generic)out.putInt(v);for(int v:corners)out.putInt(v);
        return out.array();
    }
    static CompactQuadSource decode(byte[] bytes,int materials){
        if(bytes.length<HEADER||bytes.length>64*1024*1024)throw new IllegalArgumentException("Invalid compact source length");
        var in=ByteBuffer.wrap(bytes);if(in.getInt()!=MAGIC)throw new IllegalArgumentException("Invalid compact source magic");
        int n=in.getInt(),a=in.getInt(),l=in.getInt(),r=in.getInt(),g=in.getInt(),flags=in.getInt(),c=in.getInt();
        if(n<0||n>QuadMesh.MAX_QUADS||a<0||a>n||r<0||r>n||g<0||g>n||(l!=0&&l!=a)||(flags&~3)!=0
                ||c!=g*5||HEADER+n*8L+a*8L+l*4L+r*8L+g*32L+c*4L!=bytes.length)
            throw new IllegalArgumentException("Invalid compact source dimensions");
        int[] records=new int[n*2],lights=new int[l],generic=new int[g*8],corners=new int[c];long[] attrs=new long[a],rects=new long[r];
        for(int i=0;i<records.length;i++)records[i]=in.getInt();for(int i=0;i<a;i++)attrs[i]=in.getLong();for(int i=0;i<l;i++)lights[i]=in.getInt();
        for(int i=0;i<r;i++)rects[i]=in.getLong();for(int i=0;i<generic.length;i++)generic[i]=in.getInt();for(int i=0;i<c;i++)corners[i]=in.getInt();
        var source=new CompactQuadSource(records,attrs,lights,rects,generic,corners,(flags&1)!=0,(flags&2)!=0);
        for(int q=0;q<n;q++){
            int token=records[q*2],id=records[q*2+1];
            if(token<0){if((token&RECT)!=0||(token&INDEX)>=g||(id!=0&&id!=-1))throw new IllegalArgumentException("Invalid native spill");}
            else if(id<0||id>=a||((token&RECT)!=0?(token&INDEX)>=r:(token&0xe0000000)!=0))throw new IllegalArgumentException("Invalid compact record");
            int meta=source.metadata(q);
            if((meta&0x80000000)!=0||((meta>>>24)&7)>5||((meta>>>27)&3)>2||(meta&65535)>=materials
                    ||(meta&(QuadMesh.DETAIL_FLAG|QuadMesh.COARSE_LIGHT_FLAG))==(QuadMesh.DETAIL_FLAG|QuadMesh.COARSE_LIGHT_FLAG)
                    ||(meta&QuadMesh.COARSE_LIGHT_FLAG)!=0&&(!source.hasCorners||token>=0&&l==0)
                    ||token>=0&&(meta&QuadMesh.DETAIL_FLAG)!=0)throw new IllegalArgumentException("Invalid compact metadata");
            if(token>=0){
                long rect=source.rectangle(q);
                if(rect<0||(rect>>>54)!=0||((rect>>>30)&1023)==0||((rect>>>40)&1023)==0)throw new IllegalArgumentException("Invalid compact rectangle");
                for(int corner=0;corner<4;corner++)for(int axis=0;axis<3;axis++)if(fixed(rect,(meta>>>24)&7,corner,axis)>65535)throw new IllegalArgumentException("Rectangle coordinate overflow");
            }else if((meta&QuadMesh.DETAIL_FLAG)!=0){
                int at=(token&INDEX)*8;
                if((generic[at+1]&0xffff0000)!=0||((generic[at+2]|generic[at+3]|generic[at+4]|generic[at+5])&0xc0000000)!=0)throw new IllegalArgumentException("Invalid native geometry");
            }
        }
        return source;
    }

    static final class Builder {
        int[] records=new int[64],generic=new int[0],corners=new int[0],slots=new int[32],lights=new int[16],usedSlots=new int[16];
        long[] attributes=new long[16],rectangles=new long[0];
        int count,attributeCount,rectangleCount,genericCount;boolean hasCorners,fillNormals;
        long lastAttrKey0,lastAttrKey1;int lastAttrLight0,lastAttrLight1,lastAttrId0=-1,lastAttrId1=-1;
        int minX=Integer.MAX_VALUE,minY=Integer.MAX_VALUE,minZ=Integer.MAX_VALUE,maxX=Integer.MIN_VALUE,maxY=Integer.MIN_VALUE,maxZ=Integer.MIN_VALUE;
        String[] palette;boolean[] used=new boolean[0];final int[] temporary=new int[8],temporaryCorners=new int[5];
        Builder(String[] palette){reset(palette);}
        void reset(String[] palette){
            reset(palette,palette.length);
        }
        void reset(String[] palette,int paletteCount){
            this.palette=palette;this.paletteCount=paletteCount;
            if(attributeCount>0){
                if(attributeCount*4<slots.length)for(int i=0;i<attributeCount;i++)slots[usedSlots[i]]=0;
                else Arrays.fill(slots,0);
            }
            count=attributeCount=rectangleCount=genericCount=0;hasCorners=fillNormals=false;lastAttrId0=-1;lastAttrId1=-1;
            minX=minY=minZ=Integer.MAX_VALUE;maxX=maxY=maxZ=Integer.MIN_VALUE;
            if(used.length<paletteCount)used=new boolean[paletteCount];else Arrays.fill(used,0,paletteCount,false);used[0]=true;
        }
        int paletteCount;
        void clearAndTrim(){
            palette=null;
            if(records.length>131072)records=new int[64];
            if(attributes.length>8192){attributes=new long[16];lights=new int[16];usedSlots=new int[16];slots=new int[32];attributeCount=0;}
            if(rectangles.length>8192)rectangles=new long[0];
            if(generic.length>65536){generic=new int[0];corners=new int[0];}
        }
        private static int hash(long key,int light){long h=key^Integer.toUnsignedLong(light)*0x9e3779b97f4a7c15L;h^=h>>>33;h*=0xff51afd7ed558ccdL;return (int)(h^(h>>>33));}
        private void rehash(){
            slots=new int[slots.length*2];
            int mask=slots.length-1;
            for(int i=0;i<attributeCount;i++){int at=hash(attributes[i],lights[i])&mask;while(slots[at]!=0)at=(at+1)&mask;slots[at]=i+1;usedSlots[i]=at;}
        }
        private int attribute(int meta,int color,int light){
            long key=Integer.toUnsignedLong(meta)|(Integer.toUnsignedLong(color)<<32);
            if(lastAttrId0>=0&&lastAttrKey0==key&&lastAttrLight0==light)return lastAttrId0;
            if(lastAttrId1>=0&&lastAttrKey1==key&&lastAttrLight1==light){
                long tk=lastAttrKey0;int tl=lastAttrLight0,ti=lastAttrId0;
                lastAttrKey0=key;lastAttrLight0=light;lastAttrId0=lastAttrId1;
                lastAttrKey1=tk;lastAttrLight1=tl;lastAttrId1=ti;
                return lastAttrId0;
            }
            if((attributeCount+1)*2>slots.length)rehash();
            int mask=slots.length-1;
            int at=hash(key,light)&mask;
            while(slots[at]!=0){
                int id=slots[at]-1;
                if(attributes[id]==key&&lights[id]==light){
                    lastAttrKey1=lastAttrKey0;lastAttrLight1=lastAttrLight0;lastAttrId1=lastAttrId0;
                    lastAttrKey0=key;lastAttrLight0=light;lastAttrId0=id;
                    return id;
                }
                at=(at+1)&mask;
            }
            if(attributeCount==attributes.length){
                int nextLen=attributes.length*2;
                attributes=Arrays.copyOf(attributes,nextLen);lights=Arrays.copyOf(lights,nextLen);usedSlots=Arrays.copyOf(usedSlots,nextLen);
            }
            int id=attributeCount++;attributes[id]=key;lights[id]=light;slots[at]=id+1;usedSlots[id]=at;
            lastAttrKey1=lastAttrKey0;lastAttrLight1=lastAttrLight0;lastAttrId1=lastAttrId0;
            lastAttrKey0=key;lastAttrLight0=light;lastAttrId0=id;
            return id;
        }
        private void record(int token,int attr,int meta){
            if(count==QuadMesh.MAX_QUADS)throw new IllegalArgumentException("Too many compact quads");
            if((count+1)*2>records.length)records=Arrays.copyOf(records,Math.min(QuadMesh.MAX_QUADS*2,records.length*2));
            records[count*2]=token;records[count*2+1]=attr;count++;used[meta&65535]=true;
        }
        void rectangle(int face,int slice,int u,int v,int spanU,int spanV,int scale,int meta,int color,int light){
            int axis=face>>>1;
            int bx=axis==0?slice+(face&1):(axis==2?u:v);
            int by=axis==1?slice+(face&1):(axis==0?u:v);
            int bz=axis==2?slice+(face&1):(axis==1?u:v);
            if(scale>0&&scale<=64&&(scale&(scale-1))==0&&((bx|by|bz)&~31)==0&&spanU>=1&&spanU<=32&&spanV>=1&&spanV<=32
                    &&(meta&QuadMesh.COARSE_LIGHT_FLAG)==0){
                int shift=4+Integer.numberOfTrailingZeros(scale);
                int ix=bx<<shift,iy=by<<shift,iz=bz<<shift,isu=spanU<<shift,isv=spanV<<shift;
                int ex=ix+(axis==1?isv:axis==2?isu:0);
                int ey=iy+(axis==0?isu:axis==2?isv:0);
                int ez=iz+(axis==0?isv:axis==1?isu:0);
                if(ix<minX)minX=ix;if(ex>maxX)maxX=ex;
                if(iy<minY)minY=iy;if(ey>maxY)maxY=ey;
                if(iz<minZ)minZ=iz;if(ez>maxZ)maxZ=ez;
                int grid=fastGrid(ix,iy,iz,isu,isv);
                record(grid,attribute(meta,color,light),meta);
                return;
            }
            long x=(long)bx*scale*16,y=(long)by*scale*16,z=(long)bz*scale*16;
            long su=(long)spanU*scale*16,sv=(long)spanV*scale*16;
            rectangleFixed(face,x,y,z,su,sv,meta,color,light);
        }
        void rectangleFixed(int face,long x,long y,long z,long su,long sv,int meta,int color,int light){
            if(x<0||y<0||z<0||x>65535||y>65535||z>65535||su<=0||sv<=0||su>65535||sv>65535)
                throw new IllegalArgumentException("Rectangle outside coordinate range");
            int axis=face>>>1,ua=(axis+1)%3,va=(axis+2)%3;
            long uOrigin=ua==0?x:ua==1?y:z,vOrigin=va==0?x:va==1?y:z;
            if(uOrigin+su>65535||vOrigin+sv>65535)throw new IllegalArgumentException("Rectangle outside coordinate range");
            int ix=(int)x,iy=(int)y,iz=(int)z,isu=(int)su,isv=(int)sv;
            int ex=ix+(axis==1?isv:axis==2?isu:0);
            int ey=iy+(axis==0?isu:axis==2?isv:0);
            int ez=iz+(axis==0?isv:axis==1?isu:0);
            if(ix<minX)minX=ix;if(ex>maxX)maxX=ex;
            if(iy<minY)minY=iy;if(ey>maxY)maxY=ey;
            if(iz<minZ)minZ=iz;if(ez>maxZ)maxZ=ez;
            if((meta&QuadMesh.COARSE_LIGHT_FLAG)!=0)hasCorners=true;
            int grid=fastGrid(ix,iy,iz,isu,isv);
            if(grid>=0){
                record(grid,attribute(meta,color,light),meta);
                return;
            }
            long r=CompactQuadSource.rectangle(ix,iy,iz,isu,isv);
            if(r<0){
                TileMesher.writeRectangleFixed(temporary,0,face,x,y,z,su,sv,meta&65535,(meta>>>16)&255,(meta>>>27)&3,color);
                temporary[6]=meta;Arrays.fill(temporaryCorners,0,4,color);temporaryCorners[4]=light;generic(temporary,temporaryCorners);records[(count-1)*2+1]=-1;return;
            }
            if(rectangleCount==rectangles.length)rectangles=Arrays.copyOf(rectangles,Math.max(16,rectangles.length*2));
            rectangles[rectangleCount]=r;
            record(RECT|rectangleCount++,attribute(meta,color,light),meta);
        }
        void generic(int[] words,int[] cornerWords){
            if((genericCount+1)*8>generic.length){generic=Arrays.copyOf(generic,Math.max(128,generic.length*2));corners=Arrays.copyOf(corners,generic.length/8*5);}
            System.arraycopy(words,0,generic,genericCount*8,8);System.arraycopy(cornerWords,0,corners,genericCount*5,5);
            record(FULL|genericCount++,0,words[6]);
        }
        void append(QuadMesh mesh,int[] remap){
            if(mesh.quadCount()>0)hasCorners=true;
            for(int q=0;q<mesh.quadCount();q++){
                for(int w=0;w<8;w++)temporary[w]=mesh.wordAt(q*8+w);
                temporary[6]=(temporary[6]&0xffff0000)|remap[temporary[6]&65535];
                mesh.copyCornerAttributes(q,temporaryCorners,0);generic(temporary,temporaryCorners);
            }
        }
        void syncPalette(String[] palette,int paletteCount){
            this.palette=palette;this.paletteCount=paletteCount;
            if(used.length<paletteCount){int prev=used.length;used=Arrays.copyOf(used,paletteCount);Arrays.fill(used,prev,paletteCount,false);}
        }
        QuadMesh finish(){return finish(false);}
        QuadMesh finish(boolean sortKeys){
            if(count==0)return QuadMesh.empty();
            int len=paletteCount;
            int[] remap=new int[len];int usedCount=0;for(int i=0;i<len;i++)if(used[i])usedCount++;
            String[] keys=new String[usedCount];int k=0;for(int i=0;i<len;i++)if(used[i])keys[k++]=palette[i];
            if(sortKeys&&usedCount>2){
                Arrays.sort(keys,1,usedCount);
                for(int i=1;i<len;i++)if(used[i])remap[i]=Arrays.binarySearch(keys,1,usedCount,palette[i]);
            }else{
                for(int i=0,idx=0;i<len;i++)if(used[i])remap[i]=idx++;
            }
            long[] attrs=Arrays.copyOf(attributes,attributeCount);boolean gradient=false;
            for(int i=0;i<attrs.length;i++){int meta=(int)attrs[i];attrs[i]=(attrs[i]&0xffffffff00000000L)|Integer.toUnsignedLong((meta&0xffff0000)|remap[meta&65535]);gradient|=(meta&QuadMesh.COARSE_LIGHT_FLAG)!=0;}
            int[] full=Arrays.copyOf(generic,genericCount*8);
            for(int i=6;i<full.length;i+=8)full[i]=(full[i]&0xffff0000)|remap[full[i]&65535];
            var source=new CompactQuadSource(Arrays.copyOf(records,count*2),attrs,gradient?Arrays.copyOf(lights,attributeCount):new int[0],
                    Arrays.copyOf(rectangles,rectangleCount),full,Arrays.copyOf(corners,genericCount*5),hasCorners,fillNormals);
            QuadMesh.Bounds precomputed=genericCount==0&&maxX>=0?new QuadMesh.Bounds(minX/16f,minY/16f,minZ/16f,maxX/16f,maxY/16f,maxZ/16f):null;
            return QuadMesh.fromCompactSource(source,keys,precomputed);
        }
    }
}
