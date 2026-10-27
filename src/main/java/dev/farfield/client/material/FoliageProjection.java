package dev.farfield.client.material;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.util.ARGB;

/** Stable shared leaf proxies. Texture perforations disappear; authored quad geometry stays intact. */
final class FoliageProjection {
    private FoliageProjection() {}

    static boolean supported(boolean leaves,boolean animated,List<ProjectedModel.Surface> surfaces){
        return leaves&&!animated&&!surfaces.isEmpty()&&surfaces.stream().noneMatch(surface->surface.layer()==2);
    }

    static List<ProjectedModel.Surface> solid(List<ProjectedModel.Surface> surfaces){
        var textures=new IdentityHashMap<ProjectedModel.Texture,ProjectedModel.Texture>();
        var result=new ArrayList<ProjectedModel.Surface>(surfaces.size());
        for(var surface:surfaces){
            var texture=textures.computeIfAbsent(surface.texture(),FoliageProjection::fill);
            result.add(new ProjectedModel.Surface(surface.positions(),surface.uv(),surface.colors(),texture,surface.tinted(),0));
        }
        return List.copyOf(result);
    }

    private static ProjectedModel.Texture fill(ProjectedModel.Texture texture){
        int[] pixels=texture.argb();long alpha=0;double red=0,green=0,blue=0;
        for(int pixel:pixels){
            int a=pixel>>>24;alpha+=a;
            red+=ARGB.srgbToLinearChannel(pixel>>>16&255)*a;
            green+=ARGB.srgbToLinearChannel(pixel>>>8&255)*a;
            blue+=ARGB.srgbToLinearChannel(pixel&255)*a;
        }
        // A deliberately invisible resource remains invisible.
        if(alpha==0)return texture;
        int average=ARGB.linearToSrgbChannel((float)(red/alpha))<<16
                |ARGB.linearToSrgbChannel((float)(green/alpha))<<8|ARGB.linearToSrgbChannel((float)(blue/alpha));
        for(int i=0;i<pixels.length;i++)pixels[i]=0xff000000|((pixels[i]>>>24)==0?average:pixels[i]&0xffffff);
        return new ProjectedModel.Texture(texture.width(),texture.height(),pixels);
    }
}
