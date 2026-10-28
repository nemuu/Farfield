// Indexed draw counts already exclude whole back-facing groups. Map only the
// remaining logical quad indices, keeping one command and one instance per part.
int lodOriginalQuad(int visible) {
#ifndef LOD_PACK_SHADOW
    if((TransitionInfo&1024u)!=0u){
        uvec3 counts=geometryTexel(GeometryInfo.x-4u).xyz;
        uint mask=(TransitionInfo>>11u)&63u;int base=0;
        for(uint face=0u;face<6u;face++){
            int n=int((counts[face>>1u]>>((face&1u)*15u))&32767u);
            if((mask&(1u<<face))!=0u){if(visible<n)return base+visible;visible-=n;}
            base+=n;
        }
    }
#endif
    return visible;
}
