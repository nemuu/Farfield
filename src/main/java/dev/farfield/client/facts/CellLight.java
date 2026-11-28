package dev.farfield.client.facts;

/** Six face bytes plus the legacy aggregate byte. No emission leaks into unrelated faces. */
final class CellLight {
    private static final boolean UNIFORM=Boolean.parseBoolean(System.getProperty("farfield.uniformLightReuse","true"));
    private CellLight() {}
    static int max(int a,int b){return Math.max(a&15,b&15)|Math.max(a>>>4,b>>>4)<<4;}
    static long combine(int center,int west,int east,int down,int up,int north,int south,int emission,boolean full) {
        // Interior dark cells and uniform sky regions share all seven samples. The
        // aggregate excludes emission exactly as in the general face-light path.
        if(UNIFORM&&((west^center)|(east^center)|(down^center)|(up^center)|(north^center)|(south^center))==0){
            long face=(center&240)|Math.max(emission,center&15);return face*0x010101010101L|((long)center<<48);
        }
        return combineScalar(center,west,east,down,up,north,south,emission,full);
    }
    static long combineScalar(int center,int west,int east,int down,int up,int north,int south,int emission,boolean full) {
        int aggregate=max(max(max(center,west),max(east,down)),max(max(up,north),south));
        if(!full){long face=(center&240)|Math.max(emission,center&15);return face*0x010101010101L|((long)aggregate<<48);}
        return (long)((west&240)|Math.max(emission,west&15))
                |((long)((east&240)|Math.max(emission,east&15))<<8)
                |((long)((down&240)|Math.max(emission,down&15))<<16)
                |((long)((up&240)|Math.max(emission,up&15))<<24)
                |((long)((north&240)|Math.max(emission,north&15))<<32)
                |((long)((south&240)|Math.max(emission,south&15))<<40)|((long)aggregate<<48);
    }
    static long combineFluid(int center,int west,int east,int down,int up,int north,int south,int emission) {
        if(UNIFORM&&((west^center)|(east^center)|(down^center)|(up^center)|(north^center)|(south^center))==0){
            long face=(center&240)|Math.max(emission,center&15);return face*0x010101010101L|((long)center<<48);
        }
        return combineFluidScalar(center,west,east,down,up,north,south,emission);
    }
    static long combineFluidScalar(int center,int west,int east,int down,int up,int north,int south,int emission) {
        int fw=max(center,west),fe=max(center,east),fd=max(center,down),
                fu=max(center,up),fn=max(center,north),fs=max(center,south);
        int aggregate=max(max(max(fw,fe),max(fd,fu)),max(fn,fs));
        return (long)((fw&240)|Math.max(emission,fw&15))
                |((long)((fe&240)|Math.max(emission,fe&15))<<8)
                |((long)((fd&240)|Math.max(emission,fd&15))<<16)
                |((long)((fu&240)|Math.max(emission,fu&15))<<24)
                |((long)((fn&240)|Math.max(emission,fn&15))<<32)
                |((long)((fs&240)|Math.max(emission,fs&15))<<40)|((long)aggregate<<48);
    }
}
