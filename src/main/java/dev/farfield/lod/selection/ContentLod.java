package dev.farfield.lod.selection;

/** Retained reduction metadata and verified-empty marker. Selection uses projected node area. */
public final class ContentLod {
    /** Explicit diagnostic only: ordinary clients keep adaptive selection. */
    public static final int FORCED_LEVEL=Math.clamp(Integer.getInteger("farfield.forceLodLevel",-1),-1,dev.farfield.lod.hierarchy.HierarchyStorage.DEFAULT_MAX_LEVEL);
    public static final int MAX_CODE=0xffffff; // upper 24 node-flag bits; final code means unbounded
    public static final int EMPTY_CODE=MAX_CODE-1; // verified empty geometry with zero reduction loss
    private ContentLod() {}
    public static boolean enabled(){return !Boolean.getBoolean("farfield.disableContentLod");}
    /** Zero means unknown metadata. Loss codes remain compatible with existing caches and diagnostics. */
    public static int code(int level,float error){
        if(!validError(error))throw new IllegalArgumentException("Invalid reduction error");
        if(level==0||error<0||!enabled())return 0;
        double rounded=Math.ceil(error*256.0)+1;
        return rounded>=EMPTY_CODE?MAX_CODE:(int)rounded;
    }
    public static float worldError(int level,int code){
        if(code<1||code>MAX_CODE)throw new IllegalArgumentException("Unknown or invalid content error code");
        if(code==MAX_CODE)return Float.POSITIVE_INFINITY;
        if(code==EMPTY_CODE)return 0;
        // Uniform geometry still needs a sampling floor for texture/material detail.
        return Math.max((code-1)/256f,(1<<level)*.5f);
    }
    public static boolean validError(float error){return Float.isFinite(error)&&(error==-1||error>=0&&error<=dev.farfield.lod.VoxelTile.MAX_CELL_SIZE*32f);}
}
