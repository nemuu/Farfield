package dev.farfield.client.material;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;

/** Converts every static model quad into bounded resource-independent software inputs. */
final class SharedModelBaker {
    static final int MAX_LIVE_LAYERS = 16;
    record AnimatedFace(boolean animated, List<BakedQuad> quads, List<ProjectedModel.Surface> surfaces) {}
    private SharedModelBaker() {}
    static ProjectedModel.Face[] bake(List<BlockStateModelPart> parts) {
        return ProjectedModel.bake(input(parts, null));
    }
    static ProjectedModel.Face[] bake(List<BlockStateModelPart> parts, Map<Integer, Integer> worldTints) {
        return ProjectedModel.bake(input(parts, worldTints));
    }
    static List<ProjectedModel.Surface> input(List<BlockStateModelPart> parts, Map<Integer, Integer> worldTints) {
        List<ProjectedModel.Surface> surfaces = new ArrayList<>();
        var textures = new IdentityHashMap<TextureAtlasSprite, ProjectedModel.Texture>();
        List<BakedQuad> quads = new ArrayList<>();
        for (var part : parts) {
            for (Direction direction : Direction.values()) append(quads,part.getQuads(direction));
            append(quads,part.getQuads(null));
        }
        for (var quad : quads) {
            TextureAtlasSprite sprite = quad.materialInfo().sprite();
            if (!sprite.atlasLocation().equals(TextureAtlas.LOCATION_BLOCKS))
                throw new IllegalArgumentException("Model uses a non-block atlas");
            if (!textures.containsKey(sprite) && textures.size() >= 64)
                throw new IllegalArgumentException("Model exceeds copied texture budget");
            ProjectedModel.Texture texture = textures.computeIfAbsent(sprite, SharedModelBaker::texture);
            float[] p = new float[12], uv = new float[8]; int[] colors = new int[4];
            for (int i=0;i<4;i++) {
                var vertex=quad.position(i);p[i*3]=vertex.x();p[i*3+1]=vertex.y();p[i*3+2]=vertex.z();
                uv[i*2]=(UVPair.unpackU(quad.packedUV(i))-sprite.getU0())/(sprite.getU1()-sprite.getU0());
                uv[i*2+1]=(UVPair.unpackV(quad.packedUV(i))-sprite.getV0())/(sprite.getV1()-sprite.getV0());
                colors[i]=quad.bakedColors().color(i);
                if (worldTints != null && quad.materialInfo().isTinted())
                    colors[i] = TintMaterialKey.multiply(colors[i], worldTints.getOrDefault(quad.materialInfo().tintIndex(), -1));
            }
            int layer=switch(quad.materialInfo().layer()){case SOLID->0;case CUTOUT->1;case TRANSLUCENT->2;};
            surfaces.add(new ProjectedModel.Surface(p,uv,colors,texture,worldTints == null && quad.materialInfo().isTinted(),layer));
        }
        return List.copyOf(surfaces);
    }

    static AnimatedFace animatedFace(List<BlockStateModelPart> parts, int face) {
        var facing = new ArrayList<BakedQuad>();
        for(var part:parts) {
            for(var direction:Direction.values()) for(var quad:part.getQuads(direction)) if(faces(quad,face)) facing.add(quad);
            for(var quad:part.getQuads(null)) if(faces(quad,face)) facing.add(quad);
        }
        boolean animated=facing.stream().anyMatch(quad->quad.materialInfo().sprite().contents().isAnimated());
        if(!animated || facing.isEmpty() || facing.size()>MAX_LIVE_LAYERS)
            return new AnimatedFace(animated,List.of(),List.of());
        try {
            var surfaces=new ArrayList<ProjectedModel.Surface>();
            for(var quad:facing)surfaces.add(liveSurface(quad));
            // Validate once on the resource owner. The worker repeats the bounded projection
            // without borrowing any model or texture objects from this thread.
            ProjectedModel.liveTextureFaces(surfaces,face);
            return new AnimatedFace(true,List.copyOf(facing),List.copyOf(surfaces));
        } catch(IllegalArgumentException unsupported) {return new AnimatedFace(true,List.of(),List.of());}
    }
    private static ProjectedModel.Surface liveSurface(BakedQuad quad) {
        if(!quad.materialInfo().sprite().atlasLocation().equals(TextureAtlas.LOCATION_BLOCKS))
            throw new IllegalArgumentException("Live face uses a non-block atlas");
        float[] p=new float[12];
        for(int i=0;i<4;i++) {
            if(quad.bakedColors().color(i)!=-1)throw new IllegalArgumentException("Live face has baked vertex color");
            var vertex=quad.position(i);p[i*3]=vertex.x();p[i*3+1]=vertex.y();p[i*3+2]=vertex.z();
        }
        int layer=switch(quad.materialInfo().layer()){case SOLID->0;case CUTOUT->1;case TRANSLUCENT->2;};
        return new ProjectedModel.Surface(p,new float[8],new int[]{-1,-1,-1,-1},
                new ProjectedModel.Texture(1,1,new int[]{-1}),false,layer);
    }

    private static boolean faces(BakedQuad quad,int face) {
        var a=quad.position(0);var b=quad.position(1);var c=quad.position(2);
        float ax=b.x()-a.x(),ay=b.y()-a.y(),az=b.z()-a.z(),bx=c.x()-a.x(),by=c.y()-a.y(),bz=c.z()-a.z();
        float normal=switch(face/2){case 0->ay*bz-az*by;case 1->az*bx-ax*bz;default->ax*by-ay*bx;};
        return normal*((face&1)==0?-1:1)>.000001f;
    }
    private static void append(List<BakedQuad> destination,List<BakedQuad> source) {
        for(var quad:source) {
            if(destination.size()>=ProjectedModel.MAX_QUADS)throw new IllegalArgumentException("Model exceeds quad budget");
            destination.add(quad);
        }
    }
    private static ProjectedModel.Texture texture(TextureAtlasSprite sprite) {
        // Projection is 16². A bounded 128² source sample avoids allocating full high-resolution packs.
        int sourceW=sprite.contents().width(),sourceH=sprite.contents().height();
        int w=Math.min(sourceW,128),h=Math.min(sourceH,128);
        int[] pixels=new int[w*h];
        // Frame zero occupies the sheet's top-left frame. This borrowed image API exists
        // on both early and later 26.3 NeoForge builds; NativeImage.getPixel returns ARGB.
        var image=sprite.contents().getOriginalImage();
        for(int y=0;y<h;y++)for(int x=0;x<w;x++)
            pixels[x+y*w]=image.getPixel(Math.min(sourceW-1,(int)((x+.5)*sourceW/w)),
                    Math.min(sourceH-1,(int)((y+.5)*sourceH/h)));
        return new ProjectedModel.Texture(w,h,pixels);
    }

    /** Pure-fluid coarse proxy: retain still/flow atlas animation, but use the state's actual height. */
    static List<ProjectedModel.Surface> fluidInput(float height) {
        height=Math.clamp(height,0,1);
        var white=new ProjectedModel.Texture(1,1,new int[]{-1});
        float[][] corners={
                {0,0,0,0,0,1,0,height,1,0,height,0}, {1,0,1,1,0,0,1,height,0,1,height,1},
                {0,0,1,0,0,0,1,0,0,1,0,1}, {0,height,0,0,height,1,1,height,1,1,height,0},
                {1,0,0,0,0,0,0,height,0,1,height,0}, {0,0,1,1,0,1,1,height,1,0,height,1}};
        List<ProjectedModel.Surface> surfaces=new ArrayList<>();
        for(var p:corners)surfaces.add(new ProjectedModel.Surface(p,new float[]{0,1,1,1,1,0,0,0},
                new int[]{-1,-1,-1,-1},white,false,2));
        return List.copyOf(surfaces);
    }
}
