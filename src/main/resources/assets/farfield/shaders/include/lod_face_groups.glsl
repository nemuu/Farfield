// Indexed draw counts already exclude whole back-facing groups. Map only the
// remaining logical quad indices, keeping one command and one instance per part.
int lodOriginalQuad(int visible) {
#ifndef LOD_PACK_SHADOW
    if((TransitionInfo&1024u)!=0u){
        uint v=uint(visible);
        uint t0=FaceCounts.x&32767u;
        uint t1=FaceCounts.y&32767u;
        uint off=v<t0?((FaceCounts.x>>15u)&32767u):(v<t1?((FaceCounts.y>>15u)&32767u):(FaceCounts.z&32767u));
        return visible+int(off);
    }
#endif
    return visible;
}
