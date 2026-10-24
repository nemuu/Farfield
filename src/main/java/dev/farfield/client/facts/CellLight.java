package dev.farfield.client.facts;

/** Six face bytes plus the legacy aggregate byte. No emission leaks into unrelated faces. */
final class CellLight {
    private CellLight() {}
    static int max(int a,int b){return Math.max(a&15,b&15)|Math.max(a>>>4,b>>>4)<<4;}
    static long combine(int center,int west,int east,int down,int up,int north,int south,int emission,boolean full) {
        int aggregate=max(max(max(center,west),max(east,down)),max(max(up,north),south));
        if(!full){long face=(center&240)|Math.max(emission,center&15);return face*0x010101010101L|((long)aggregate<<48);}
        return (long)((west&240)|Math.max(emission,west&15))
                |((long)((east&240)|Math.max(emission,east&15))<<8)
                |((long)((down&240)|Math.max(emission,down&15))<<16)
                |((long)((up&240)|Math.max(emission,up&15))<<24)
                |((long)((north&240)|Math.max(emission,north&15))<<32)
                |((long)((south&240)|Math.max(emission,south&15))<<40)|((long)aggregate<<48);
    }
}
