package dev.farfield.client.render;

import dev.farfield.lod.QuadMesh;

/** Read-only geometry, with an optional layer overlay; no mesh-sized word copy. */
final class QuadView {
    private static final int[][] CORNERS={{0,4,6,2},{4,0,2,6},{4,0,1,5},{0,4,5,1},{1,0,2,3},{0,1,3,2}};
    final QuadMesh mesh;
    final int[] words,layers;
    QuadView(QuadMesh mesh,int[] words,int[] layers){this.mesh=mesh;this.words=words;this.layers=layers;}
    int count(){return mesh.quadCount();}
    int attributeCount(){return words==null?mesh.compactAttributeCount():0;}
    int attributeId(int quad){return words==null?mesh.compactAttributeId(quad):-1;}

    int metadata(int q){
        int value=words==null?mesh.metadata(q):words[q*8+6];
        if(layers!=null&&(value&65535)!=0){int token=((value&65535)<<3)|((value>>>24)&7);value=(value&~(3<<27))|(layers[token]<<27);}
        return value;
    }
    int color(int q){return words==null?mesh.color(q):words[q*8+7];}
    int word(int q,int word){return word==6?metadata(q):words==null?mesh.encodedWord(q,word):words[q*8+word];}
    int fixed(int q,int corner,int axis){int c=corner*3+axis;return (word(q,c/2)>>>((c&1)*16))&65535;}
    int cornerColor(int q,int c){return mesh.cornerColor(q,c);}
    int cornerLight(int q,int c){return mesh.cornerLight(q,c);}
    long rectangle(int q){
        int meta=metadata(q);if((meta&QuadMesh.DETAIL_FLAG)!=0)return -1;
        if(words==null){long r=mesh.compactRectangle(q);if(r>=0)return r;}
        int face=(meta>>>24)&7;if(face>5)return -1;
        int x=65535,y=65535,z=65535,xx=0,yy=0,zz=0;
        for(int c=0;c<4;c++){int a=fixed(q,c,0),b=fixed(q,c,1),d=fixed(q,c,2);x=Math.min(x,a);y=Math.min(y,b);z=Math.min(z,d);xx=Math.max(xx,a);yy=Math.max(yy,b);zz=Math.max(zz,d);}
        int dx=xx-x,dy=yy-y,dz=zz-z,axis=face/2;
        if((axis==0?dx:axis==1?dy:dz)!=0)return -1;
        int u=axis==0?dy:axis==1?dz:dx,v=axis==0?dz:axis==1?dx:dy;if(u==0||v==0)return -1;
        for(int c=0;c<4;c++){int bits=CORNERS[face][c];
            if(fixed(q,c,0)!=x+((bits&1)!=0?dx:0)||fixed(q,c,1)!=y+((bits&2)!=0?dy:0)||fixed(q,c,2)!=z+((bits&4)!=0?dz:0))return -1;}
        int max=Math.max(Math.max(Math.max(x,y),z),Math.max(u,v)),shift=max<=1023?0:32-Integer.numberOfLeadingZeros(max)-10;
        if(((x|y|z|u|v)&((1<<shift)-1))!=0)return -1;
        return (long)(x>>>shift)|((long)(y>>>shift)<<10)|((long)(z>>>shift)<<20)|((long)(u>>>shift)<<30)|((long)(v>>>shift)<<40)|((long)shift<<50);
    }
    int grid(int q){
        if(words==null){int grid=mesh.compactGrid(q);if(grid>=0)return grid;}
        return PagedGeometryCodec.gridBits(rectangle(q));
    }
}
