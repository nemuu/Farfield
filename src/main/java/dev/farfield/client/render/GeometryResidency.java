package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.NavigableSet;
import java.util.TreeSet;
import java.util.function.Predicate;

/** Stable admission order; a resident ancestor must survive every geometry eviction. */
final class GeometryResidency {
    private final NavigableSet<LodNodeKey> nonEmpty = new TreeSet<>(this::compare);
    private final Map<LodNodeKey,Long> sizes = new HashMap<>();
    private final Map<LodNodeKey,Long> failedPlans = new HashMap<>();
    private int sectionX, sectionY, sectionZ;
    private double x=8, y=8, z=8;

    void view(double x, double y, double z) {
        int sx=(int)Math.floor(x/16), sy=(int)Math.floor(y/16), sz=(int)Math.floor(z/16);
        if(sx==sectionX&&sy==sectionY&&sz==sectionZ)return;
        var keys=new ArrayList<>(nonEmpty);nonEmpty.clear();failedPlans.clear();
        sectionX=sx;sectionY=sy;sectionZ=sz;
        this.x=sx*16.0+8;this.y=sy*16.0+8;this.z=sz*16.0+8;
        nonEmpty.addAll(keys);
    }
    void put(LodNodeKey key, long bytes) {
        Long previous=sizes.put(key,bytes);
        if(previous==null||previous!=bytes)failedPlans.clear();
        if(bytes>0)nonEmpty.add(key);else nonEmpty.remove(key);
    }
    void remove(LodNodeKey key) { nonEmpty.remove(key);if(sizes.remove(key)!=null)failedPlans.clear(); }
    void clear() { nonEmpty.clear();sizes.clear();failedPlans.clear(); }

    LodNodeKey victim(LodNodeKey requested, Predicate<LodNodeKey> resident) {
        var plan=victims(requested,1,resident);return plan.isEmpty()?null:plan.getFirst();
    }
    List<LodNodeKey> victims(LodNodeKey requested, long bytes, Predicate<LodNodeKey> resident) {
        if(Objects.equals(failedPlans.get(requested),bytes))return List.of();
        var result=new ArrayList<LodNodeKey>();long freed=0;
        for(var iterator=nonEmpty.descendingIterator();iterator.hasNext();) {
            var key=iterator.next();
            if(compare(key,requested)<=0)break;
            for(var ancestor=key;ancestor.level()<GpuHierarchy.ROOT_LEVEL;) {
                ancestor=ancestor.parent();
                if(resident.test(ancestor)) {
                    result.add(key);freed+=sizes.get(key);
                    if(freed>=bytes)return List.copyOf(result);
                    break;
                }
            }
        }
        // Do not remove anything if the request still cannot fit afterwards.
        // Partial reclamation lets the smaller victims reload before every retry.
        failedPlans.put(requested,bytes);return List.of();
    }
    // Larger projected cells outrank smaller ones. Quantizing the camera to a
    // section also keeps sub-block camera jitter from churning a full cache.
    private int compare(LodNodeKey a, LodNodeKey b) {
        int c=Double.compare(priority(a),priority(b));
        if(c==0)c=Integer.compare(b.level(),a.level());
        if(c==0)c=Integer.compare(a.x(),b.x());
        if(c==0)c=Integer.compare(a.y(),b.y());
        return c==0?Integer.compare(a.z(),b.z()):c;
    }
    private double priority(LodNodeKey key) {
        double span=key.spanBlocks();return key.distanceSquaredTo(x,y,z)/(span*span);
    }

    static boolean canReclaimAfterAllocationFailure(boolean paged, long retiringBeforeUpload) {
        return !paged || retiringBeforeUpload==0;
    }
}
