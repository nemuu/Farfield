package dev.farfield.client.facts;

import dev.farfield.FarField;
import dev.farfield.lod.TileMesher;
import dev.farfield.lod.VoxelTile;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Measurement only (farfield.idL0Diff=N): every Nth L0 bake is rebuilt from the ID cells
 * of its cores ({@link TerrainRebaker#l0FromCores}) and compared cell by cell and by mesh. Counts are cells where either
 * tile has a colour; the ID tile is given the bake's boundary cover so the mesh comparison isolates appearance.
 */
public final class IdL0Probe {
    private IdL0Probe() {}
    private static final String[] FIELDS={"tiles","idNull","cells","occupancy","color","material","tint","light","layer","occlusion","faceLights",
            "detailed","fluidTiles","fluidOccupancy","fluidMaterial","fluidTint","fluidLight","fluidFaceLights","meshesEqual","quadsBake","quadsId",
            "bakeNanos","idNanos","bakeMeshNanos","idMeshNanos"};
    private static final AtomicLongArray COUNTS=new AtomicLongArray(FIELDS.length);
    private static final Map<String,Long> MATERIAL_PAIRS=new HashMap<>();
    private static int index(String field){for(int i=0;i<FIELDS.length;i++)if(FIELDS[i].equals(field))return i;throw new IllegalArgumentException(field);}
    private static void add(String field,long value){COUNTS.addAndGet(index(field),value);}

    public static void compare(VoxelTile bake,VoxelTile id,long bakeNanos,long idNanos){
        add("tiles",1);add("bakeNanos",bakeNanos);add("idNanos",idNanos);
        if(id==null){add("idNull",1);return;}
        channel(bake,id,"");
        var bakeFluid=bake.fluid();var idFluid=id.fluid();
        if(bakeFluid!=null||idFluid!=null){
            add("fluidTiles",1);
            if(bakeFluid==null||idFluid==null)add("fluidOccupancy",1);
            else channel(bakeFluid,idFluid,"fluid");
        }
        var cover=bake.boundaryCoverWords();
        var idCovered=cover==null?id:id.withBoundaryCover(cover);
        long started=System.nanoTime();var bakeMesh=TileMesher.quads(bake);long middle=System.nanoTime();
        var idMesh=TileMesher.quads(idCovered);long ended=System.nanoTime();
        add("bakeMeshNanos",middle-started);add("idMeshNanos",ended-middle);
        add("quadsBake",bakeMesh.quadCount());add("quadsId",idMesh.quadCount());
        if(bakeMesh.quadCount()==idMesh.quadCount()&&java.util.Arrays.equals(bakeMesh.words(),idMesh.words()))add("meshesEqual",1);
        long tiles=COUNTS.get(index("tiles"));
        if(tiles%500==0)FarField.LOGGER.info("FarField ID L0 probe: {}",stats());
    }

    private static void channel(VoxelTile bake,VoxelTile id,String prefix){
        int[] bc=bake.colors(),ic=id.colors(),bt=bake.tints(),it=id.tints(),bm=bake.materialIds(),im=id.materialIds();
        String[] bk=bake.materialKeys(),ik=id.materialKeys();byte[] bl=bake.lights(),il=id.lights(),by=bake.layers(),iy=id.layers(),bo=bake.occlusionMasks(),io=id.occlusionMasks();
        boolean faces=bake.hasFaceLights();
        for(int i=0;i<bc.length;i++){
            if(bc[i]==0&&ic[i]==0)continue;
            if(prefix.isEmpty())add("cells",1);
            if((bc[i]==0)!=(ic[i]==0)){add(prefix.isEmpty()?"occupancy":"fluidOccupancy",1);continue;}
            if(prefix.isEmpty()){
                if(bc[i]!=ic[i])add("color",1);
                if(by[i]!=iy[i])add("layer",1);
                if(bo[i]!=io[i])add("occlusion",1);
                if(bake.isDetailedCell(i))add("detailed",1);
            }
            if(!bk[bm[i]].equals(ik[im[i]])){
                add(prefix.isEmpty()?"material":"fluidMaterial",1);
                synchronized(MATERIAL_PAIRS){if(MATERIAL_PAIRS.size()<4096)MATERIAL_PAIRS.merge(prefix+bk[bm[i]]+" -> "+ik[im[i]],1L,Long::sum);}
            }
            if(bt[i]!=it[i])add(prefix.isEmpty()?"tint":"fluidTint",1);
            if(bl[i]!=il[i])add(prefix.isEmpty()?"light":"fluidLight",1);
            if(faces)for(int f=0;f<6;f++)if(bake.faceLight(i,f)!=id.faceLight(i,f)){add(prefix.isEmpty()?"faceLights":"fluidFaceLights",1);break;}
        }
    }

    public static Map<String,Object> stats(){
        var out=new LinkedHashMap<String,Object>();
        for(int i=0;i<FIELDS.length;i++)out.put(FIELDS[i],COUNTS.get(i));
        synchronized(MATERIAL_PAIRS){
            out.put("topMaterialPairs",MATERIAL_PAIRS.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().reversed()).limit(12)
                    .map(e->e.getKey()+"="+e.getValue()).toList());
        }
        return out;
    }
}
