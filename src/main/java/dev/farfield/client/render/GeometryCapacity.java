package dev.farfield.client.render;

/** Global accounting is wide; each independently addressed bank stays within signed byte offsets. */
record GeometryCapacity(long budgetBytes, int slabBytes, long dataBytes) {
    static final int PAGE_BYTES=65536, SLABS=4, MAX_SLAB_BYTES=64*1024*1024;
    GeometryCapacity {
        if(budgetBytes<PAGE_BYTES*8L || slabBytes<PAGE_BYTES || slabBytes%PAGE_BYTES!=0
                || slabBytes>MAX_SLAB_BYTES || dataBytes<0 || dataBytes>budgetBytes)
            throw new IllegalArgumentException("Invalid geometry capacity");
    }
    static GeometryCapacity create(long budget,int maximumSlabBytes) {
        long reserve=reserve(budget);
        int slab=(int)(Math.min(Math.min(MAX_SLAB_BYTES,maximumSlabBytes),
                (budget-reserve)/SLABS)&-((long)PAGE_BYTES));
        if(slab<PAGE_BYTES)throw new IllegalArgumentException("Geometry budget cannot hold a page bank");
        return withSlab(budget,slab);
    }
    static GeometryCapacity withSlab(long budget,int slab) {
        return new GeometryCapacity(budget,slab,(budget-reserve(budget))/slab*slab);
    }
    /** Paged geometry can reuse holes; legacy arenas still need their larger slack. */
    static long residentLimit(long budget,boolean paged) {
        // Keep at least 16 MiB for an upload burst and fence-delayed replacement.
        // Small diagnostic budgets retain the former quarter-budget reserve.
        return paged&&budget>=128L*1024*1024?budget-budget/8:budget-budget/4;
    }
    private static long reserve(long budget) {
        // Three page-table copies, up to four times physical capacity in virtual holes.
        return Math.max(PAGE_BYTES,budget/256);
    }
    int nextBankBytes(long reservedBankBytes) {
        if(reservedBankBytes<0)throw new IllegalArgumentException("Negative bank reservation");
        return (int)Math.max(0,Math.min((long)slabBytes*SLABS,dataBytes-reservedBankBytes));
    }
}
