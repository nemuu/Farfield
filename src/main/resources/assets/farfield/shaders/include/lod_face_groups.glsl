// Indexed draw counts already exclude whole back-facing groups. Map only the
// remaining logical quad indices, keeping one command and one instance per part.
int lodOriginalQuad(int visible) {
#ifndef LOD_PACK_SHADOW
    if((TransitionInfo&1024u)!=0u){
        uvec3 counts=FaceCounts;
        uint mask=(TransitionInfo>>11u)&63u;int base=0;
        int n0=int(counts.x&32767u);
        if((mask&1u)!=0u){if(visible<n0)return base+visible;visible-=n0;}
        base+=n0;
        int n1=int((counts.x>>15u)&32767u);
        if((mask&2u)!=0u){if(visible<n1)return base+visible;visible-=n1;}
        base+=n1;
        int n2=int(counts.y&32767u);
        if((mask&4u)!=0u){if(visible<n2)return base+visible;visible-=n2;}
        base+=n2;
        int n3=int((counts.y>>15u)&32767u);
        if((mask&8u)!=0u){if(visible<n3)return base+visible;visible-=n3;}
        base+=n3;
        int n4=int(counts.z&32767u);
        if((mask&16u)!=0u){if(visible<n4)return base+visible;visible-=n4;}
        base+=n4;
        return base+visible;
    }
#endif
    return visible;
}
