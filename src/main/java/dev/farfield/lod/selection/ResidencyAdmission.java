package dev.farfield.lod.selection;

/** Feedback may request work, but it cannot bypass the same retention score used by eviction. */
public final class ResidencyAdmission {
    private ResidencyAdmission() {}
    /** New details leave room for existing meshes to grow without repeatedly evicting the boundary. */
    public static long fillLimit(long budget) { return budget-budget/32; }
    public static boolean allows(boolean atCapacity,double candidatePriority,double worstRetainedPriority){
        return !atCapacity || candidatePriority < worstRetainedPriority;
    }
    /** Unknown meshes must be retainable under each saturated resource, not just the largest score. */
    public static double ceiling(boolean nonEmptyFull,double worstNonEmpty,boolean emptyFull,double worstEmpty,
                                 boolean bytesFull,double worstByBytes){
        double ceiling=Double.POSITIVE_INFINITY;
        if(nonEmptyFull)ceiling=Math.min(ceiling,worstNonEmpty);
        if(emptyFull)ceiling=Math.min(ceiling,worstEmpty);
        if(bytesFull)ceiling=Math.min(ceiling,worstByBytes);
        return ceiling;
    }
    public static boolean relieves(boolean empty,boolean overNonEmpty,boolean overEmpty,boolean overBytes){
        return overBytes || (empty ? overEmpty : overNonEmpty);
    }
}
