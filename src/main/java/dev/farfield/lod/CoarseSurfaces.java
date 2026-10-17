package dev.farfield.lod;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;

/** Bounded local surfaces inside coarse cells. Proxy occupancy stays conservative for fallback and error estimation. */
public final class CoarseSurfaces {
    public static final int OCTANT_QUADS=8192;
    public static final int MAX_PATCH_LEVEL=2;
    private CoarseSurfaces(){}
    private record Candidate(int cell,int priority,int quads){}
    private static final class Groups {
        final int[] head,next,ownerCounts;
        Groups(VoxelTile tile,boolean reduce){
            int width=reduce?(tile.width()+1)/2:tile.width(),depth=reduce?(tile.depth()+1)/2:tile.depth();
            int height=reduce?(tile.height()+1)/2:tile.height();head=new int[width*height*depth];Arrays.fill(head,-1);
            next=new int[tile.detailMesh().quadCount()];ownerCounts=new int[tile.width()*tile.height()*tile.depth()];
            for(int quad=next.length-1;quad>=0;quad--){
                int owner=tile.detailOwnerCell(quad),x=owner%tile.width(),z=owner/tile.width()%tile.depth(),y=owner/(tile.width()*tile.depth());
                ownerCounts[owner]++;
                int cell=reduce?x/2+z/2*width+y/2*width*depth:owner;
                next[quad]=head[cell];head[cell]=quad;
            }
        }
        int count(int cell){int count=0;for(int q=head[cell];q>=0;q=next[q])count++;return count;}
    }
    static VoxelTile reduce(VoxelTile source,VoxelTile proxy){return reduce(source,proxy,OCTANT_QUADS);}
    static VoxelTile reduce(VoxelTile source,VoxelTile proxy,int budget){
        // Keep the quality patches at L1/L2. Repeating their native surfaces up to
        // L7 multiplies storage/residency while defeating distant simplification.
        if(source.cellSize()>(1<<(MAX_PATCH_LEVEL-1))||source.width()>64||source.height()>64||source.depth()>64||budget==0)return proxy;
        var groups=new Groups(source,true);var candidates=new ArrayList<Candidate>();
        int width=proxy.width(),depth=proxy.depth();
        for(int y=0;y<proxy.height();y++)for(int z=0;z<depth;z++)for(int x=0;x<width;x++){
            int cell=x+z*width+y*width*depth,occupied=0,wet=0,samples=0,priority=0;boolean fluidDetail=false;
            for(int dy=0;dy<2&&y*2+dy<source.height();dy++)for(int dz=0;dz<2&&z*2+dz<source.depth();dz++)for(int dx=0;dx<2&&x*2+dx<source.width();dx++){
                int child=x*2+dx+(z*2+dz)*source.width()+(y*2+dy)*source.width()*source.depth();samples++;
                if(source.colorAt(child)!=0)occupied++;
                if(source.layerAt(child)==1)priority=Math.max(priority,4);
                if(source.isDetailedCell(child)&&(source.occlusionAt(child)!=63||groups.ownerCounts[child]==0))priority=Math.max(priority,3);
                if(source.hasFluid()&&source.fluid().colorAt(child)!=0
                        &&(source.isDetailedCell(child)||source.colorAt(child)==0||source.occlusionAt(child)!=63)){
                    wet++;fluidDetail|=source.isDetailedCell(child);
                }
            }
            if(occupied>0&&occupied<samples)priority=Math.max(priority,1);
            if(wet>0&&(wet<samples||fluidDetail))priority=Math.max(priority,2);
            if(priority==0)continue;
            int quads=groups.count(cell);
            for(int dy=0;dy<2&&y*2+dy<source.height();dy++)for(int dz=0;dz<2&&z*2+dz<source.depth();dz++)for(int dx=0;dx<2&&x*2+dx<source.width();dx++){
                int child=x*2+dx+(z*2+dz)*source.width()+(y*2+dy)*source.width()*source.depth();
                if(!source.isDetailedCell(child))for(int f=0;f<6;f++){
                    if(TileMesher.patchFace(source,source,child,f))quads++;
                    if(source.hasFluid()&&TileMesher.patchFace(source.fluid(),source,child,f))quads++;
                }
            }
            candidates.add(new Candidate(cell,priority,quads));
        }
        candidates.sort(Comparator.comparingInt(Candidate::priority).reversed().thenComparingInt(Candidate::quads).thenComparingInt(Candidate::cell));
        var retained=new BitSet();int count=0;
        for(var candidate:candidates)if(candidate.quads<=budget-count){retained.set(candidate.cell);count+=candidate.quads;}
        if(retained.isEmpty())return proxy;
        var builder=new Builder(count);
        for(int cell=retained.nextSetBit(0);cell>=0;cell=retained.nextSetBit(cell+1)){
            for(int q=groups.head[cell];q>=0;q=groups.next[q])builder.copy(source.detailMesh(),q,0,0,0);
            int x=cell%width,z=cell/width%depth,y=cell/(width*depth);
            for(int dy=0;dy<2&&y*2+dy<source.height();dy++)for(int dz=0;dz<2&&z*2+dz<source.depth();dz++)for(int dx=0;dx<2&&x*2+dx<source.width();dx++){
                int child=x*2+dx+(z*2+dz)*source.width()+(y*2+dy)*source.width()*source.depth();
                for(int f=0;f<6;f++){
                    if(TileMesher.patchFace(source,source,child,f))builder.cell(source,source,child,f);
                    if(source.hasFluid()&&TileMesher.patchFace(source.fluid(),source,child,f))builder.cell(source.fluid(),source,child,f);
                }
            }
        }
        // Keep conservative reduction errors for now: retained patches can border approximated cells.
        return proxy.withSurfacePatches(retained.stream().toArray(),builder.finish());
    }
    /** Rebase changed octants and preserve every unchanged patch. No unknown octant is synthesized. */
    public static VoxelTile combine(LodNodeKey parent,VoxelTile proxy,VoxelTile previous,Map<LodNodeKey,VoxelTile> reduced){
        if(parent.level()>MAX_PATCH_LEVEL)return proxy;
        var tiles=new VoxelTile[8];var groups=new Groups[8];var update=new boolean[8];int count=0;
        Groups oldGroups=previous!=null&&previous.hasDetails()?new Groups(previous,false):null;
        for(var entry:reduced.entrySet()){
            int octant=(entry.getKey().x()&1)|((entry.getKey().y()&1)<<1)|((entry.getKey().z()&1)<<2);
            tiles[octant]=entry.getValue();groups[octant]=new Groups(entry.getValue(),false);update[octant]=true;
        }
        var retained=new BitSet(4096);
        for(int cell=0;cell<4096;cell++){
            int x=cell%16,y=cell/256,z=cell/16%16,octant=x/8|(y/8)<<1|(z/8)<<2;
            int local=x%8+(z%8)*8+(y%8)*64;
            if(update[octant]){if(tiles[octant].isDetailedCell(local)){retained.set(cell);count+=groups[octant].count(local);}}
            else if(oldGroups!=null&&previous.isDetailedCell(cell)){retained.set(cell);count+=oldGroups.count(cell);}
        }
        if(retained.isEmpty())return proxy;
        if(count>VoxelTile.MAX_COARSE_DETAIL_QUADS)throw new IllegalArgumentException("Coarse patch octants exceed the node budget");
        var builder=new Builder(count);
        for(int cell=retained.nextSetBit(0);cell>=0;cell=retained.nextSetBit(cell+1)){
            int x=cell%16,y=cell/256,z=cell/16%16,octant=x/8|(y/8)<<1|(z/8)<<2;
            var source=update[octant]?tiles[octant]:previous;var group=update[octant]?groups[octant]:oldGroups;
            int local=update[octant]?x%8+(z%8)*8+(y%8)*64:cell;
            int dx=(source.chunkX()-parent.originChunkX())*16,dy=source.minY()-parent.originBlockY(),dz=(source.chunkZ()-parent.originChunkZ())*16;
            for(int q=group.head[local];q>=0;q=group.next[q])builder.copy(source.detailMesh(),q,dx,dy,dz);
        }
        return proxy.withSurfacePatches(retained.stream().toArray(),builder.finish());
    }
    private static final class Builder {
        final int[] words,attributes;final float[] positions=new float[12];
        final LinkedHashMap<String,Integer> palette=new LinkedHashMap<>();int count;
        Builder(int capacity){words=new int[capacity*8];attributes=new int[capacity*5];palette.put("",0);}
        int material(String key){return palette.computeIfAbsent(key,ignored->palette.size());}
        void copy(QuadMesh source,int quad,int x,int y,int z){
            source.copyTranslated(quad,words,count,material(source.materialKeyAt(source.materialId(quad))),x,y,z);
            source.copyCornerAttributes(quad,attributes,count++);
        }
        void cell(VoxelTile tile,VoxelTile owner,int cell,int face){
            TileMesher.writePatchFace(tile,owner,cell,face,material(tile.materialKeyAt(tile.materialIdAt(cell))),words,count++,attributes,positions);
        }
        QuadMesh finish(){
            if(count*8!=words.length)throw new IllegalStateException("Coarse patch count mismatch");
            String[] keys=palette.keySet().stream().sorted().toArray(String[]::new);int[] remap=new int[palette.size()];
            palette.forEach((key,id)->remap[id]=Arrays.binarySearch(keys,key));
            for(int q=0;q<count;q++)words[q*8+6]=(words[q*8+6]&0xffff0000)|remap[words[q*8+6]&65535];
            return QuadMesh.takeOwnership(words,count,keys,attributes);
        }
    }
}
