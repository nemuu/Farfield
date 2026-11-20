package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.selection.SubtreeCoverage;
import dev.farfield.lod.selection.ContentLod;
import dev.farfield.lod.selection.ScreenSpaceView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Selects a non-overlapping GPU-ready cut without dropping previous coverage. */
final class CoverageResolver {
    private CoverageResolver() {}

    /** CPU drawing must use the same surviving coarse cover as GPU traversal after budget eviction. */
    static final class ReadyFallbackCache {
        private Set<LodNodeKey> desired, ready, active, result;
        private Set<LodNodeKey> detailBase,detailReady,detailResult,wantedSplits=Set.of();
        private ScreenSpaceView detailView;
        private long detailRevision;
        private Set<LodNodeKey> partialReady;
        private final boolean ownerOnlyL0;
        private final SubtreeCoverage coverage;
        private final SceneNodeIndex<Boolean> readyIndex = new SceneNodeIndex<>();

        ReadyFallbackCache() {
            this(GpuHierarchy.OWNER_ONLY_L0);
        }

        ReadyFallbackCache(boolean ownerOnlyL0) {
            this.ownerOnlyL0 = ownerOnlyL0;
            this.coverage = new SubtreeCoverage(GpuHierarchy.ROOT_LEVEL, dev.farfield.lod.selection.StreamingWindow.MAX_KNOWN_NODES, ownerOnlyL0);
        }

        /** Refine the safe source-distance cut with the same pixel demand as GPU traversal. */
        Set<LodNodeKey> resolve(Set<LodNodeKey> desired, Set<LodNodeKey> ready, Set<LodNodeKey> active,
                               ScreenSpaceView view,
                               java.util.function.ToIntFunction<LodNodeKey> codes,long revision) {
            return resolve(desired,ready,active,view,codes,revision,key->false,Set.of());
        }
        Set<LodNodeKey> resolve(Set<LodNodeKey> desired,Set<LodNodeKey> ready,Set<LodNodeKey> active,ScreenSpaceView view,
                java.util.function.ToIntFunction<LodNodeKey> codes,long revision,java.util.function.Predicate<LodNodeKey> underlay,Set<LodNodeKey> currentReady){
            Set<LodNodeKey> base=resolve(desired,ready,active);
            if(detailBase==base&&detailReady==ready&&detailRevision==revision&&partialReady==currentReady&&view.similar(detailView))return detailResult;
            var selected=new HashSet<LodNodeKey>();var wanted=new HashSet<LodNodeKey>();
            for(var key:base)refine(key,ready,view,codes,selected,wanted);
            for(var parent:new ArrayList<>(selected))if(underlay.test(parent)&&view.refine(parent,codes.applyAsInt(parent))){
                readyIndex.under(parent,(below,ignored)->{
                    if(below.level()>=parent.level()||!currentReady.contains(below))return;
                    for(var a=below.parent();a.level()<parent.level();a=a.parent())
                        if(currentReady.contains(a)&&!view.refine(a,codes.applyAsInt(a)))return;
                    selected.add(below);
                });
            }
            partialReady=currentReady;
            if(selected.equals(base))detailResult=base;
            else if(!selected.equals(detailResult))detailResult=Set.copyOf(selected);
            detailBase=base;detailReady=ready;detailView=view;detailRevision=revision;wantedSplits=wanted;
            return detailResult;
        }
        private void refine(LodNodeKey key,Set<LodNodeKey> ready,ScreenSpaceView view,
                            java.util.function.ToIntFunction<LodNodeKey> codes,Set<LodNodeKey> out,Set<LodNodeKey> wanted) {
            boolean present=ready.contains(key);int code=present?codes.applyAsInt(key):0;
            boolean split=key.level()>0&&(!present||code!=ContentLod.EMPTY_CODE&&view.visible(key)
                    &&(ContentLod.FORCED_LEVEL>=0?key.level()>ContentLod.FORCED_LEVEL:
                    LodHandoff.wantsChildren(wantedSplits.contains(key),view.demand(key,code))));
            if(split)wanted.add(key);
            if(present&&(!split||!coverage.descendantsCover(key))){out.add(key);return;}
            // Missing intermediate backups can be crossed only by a proven
            // complete child volume. Never make unknown octants into empty air.
            if(coverage.descendantsCover(key)){
                if(ownerOnlyL0&&key.level()==1){
                    refine(new LodNodeKey(0,key.x()<<1,key.y()<<1,key.z()<<1),ready,view,codes,out,wanted);
                }else{
                    for(var child:key.children())refine(child,ready,view,codes,out,wanted);
                }
            }
        }
        Set<LodNodeKey> resolvedCut(Set<LodNodeKey> fallback){return detailResult==null?fallback:detailResult;}
        Set<LodNodeKey> resolve(Set<LodNodeKey> desired, Set<LodNodeKey> ready, Set<LodNodeKey> active) {
            if(this.desired==desired&&this.ready==ready&&this.active==active)return result;
            if(this.ready!=ready) {
                if(ready instanceof SceneSet<LodNodeKey> next && this.ready instanceof SceneSet<LodNodeKey> previous)
                    next.changesFrom(previous,this::setReady);
                else {
                    coverage.replace(ready);readyIndex.clear();
                    for(var key:ready)if(!nonOwnerL0(key))readyIndex.put(key,Boolean.TRUE);
                }
            }
            var fallbacks=new HashSet<LodNodeKey>();
            for(var key:desired) if(!ready.contains(key)) {
                // An intentionally retired intermediate node is not missing
                // coverage: its complete ready descendants are the replacement.
                // Climbing past them would select a much coarser ancestor and
                // suppress all the fine geometry in that ancestor's footprint.
                if(coverage.covers(key)){frontier(key,ready,fallbacks);continue;}
                boolean covered=false;
                for(var parent=key;parent.level()<GpuHierarchy.ROOT_LEVEL;) {
                    parent=parent.parent();
                    if(coverage.covers(parent)){frontier(parent,ready,fallbacks);covered=true;break;}
                }
                // With no complete parent to retain, draw the known parts just
                // as GPU traversal does through missing ancestors. This is not
                // a complete-volume proof and does not invent the absent parts.
                if(!covered)readyIndex.under(key,(node,ignored)->fallbacks.add(node));
            }
            if(fallbacks.isEmpty())result=active;
            else {
                var combined=new HashSet<>(active);combined.addAll(fallbacks);
                var covered=new HashSet<LodNodeKey>();
                for(var key:combined)if(ancestorIn(key,combined)!=null)covered.add(key);
                combined.removeAll(covered);result=combined.equals(active)?active:Set.copyOf(combined);
            }
            this.desired=desired;this.ready=ready;this.active=active;return result;
        }
        private void frontier(LodNodeKey key,Set<LodNodeKey> ready,Set<LodNodeKey> result) {
            if(ready.contains(key)){result.add(key);return;}
            // Called only after the complete-volume proof, never for unknown air.
            if(ownerOnlyL0&&key.level()==1){
                frontier(new LodNodeKey(0,key.x()<<1,key.y()<<1,key.z()<<1),ready,result);
                return;
            }
            for(var child:key.children())frontier(child,ready,result);
        }
        private boolean nonOwnerL0(LodNodeKey key) {
            return ownerOnlyL0 && key.level() == 0 && ((key.x() | key.y() | key.z()) & 1) != 0;
        }
        private void setReady(LodNodeKey key,boolean present) {
            coverage.set(key,present);
            if(present){if(!nonOwnerL0(key))readyIndex.put(key,Boolean.TRUE);}
            else readyIndex.remove(key);
        }
        void clear() {
            desired=ready=active=result=detailBase=detailReady=detailResult=partialReady=null;detailView=null;wantedSplits=Set.of();coverage.clear();readyIndex.clear();
        }
    }

    /** One render-thread entry; snapshots also detach live resident key-set views. */
    static final class Cache {
        private Set<LodNodeKey> desired = Set.of();
        private Set<LodNodeKey> ready = Set.of();
        private Set<LodNodeKey> previous = Set.of();
        private Plan plan;
        private Set<LodNodeKey> result;

        Set<LodNodeKey> resolve(Set<LodNodeKey> desired, Set<LodNodeKey> ready, Set<LodNodeKey> previous) {
            boolean sameDesired = this.desired.equals(desired);
            boolean samePrevious = this.previous.equals(previous);
            if (result != null && sameDesired && this.ready.equals(ready)
                    && (samePrevious || result.equals(previous))) return result;
            if (plan == null || !sameDesired || !samePrevious) plan = new Plan(desired, previous);
            Set<LodNodeKey> resolved = plan.resolve(ready);
            this.desired = Set.copyOf(desired);
            this.ready = Set.copyOf(ready);
            this.previous = Set.copyOf(previous);
            if (result == null || !result.equals(resolved)) result = resolved;
            return result;
        }

        void clear() {
            desired = ready = previous = Set.of();
            plan = null;
            result = null;
        }
    }

    static Set<LodNodeKey> resolve(Set<LodNodeKey> desired, Set<LodNodeKey> ready, Set<LodNodeKey> previous) {
        return new Plan(desired, previous).resolve(ready);
    }

    /**
     * Both cuts are antichains: overlapping octree nodes are always ancestors.
     * Only a split or merge needs historical coverage. Compile those relations
     * once, then check ready tokens without recreating a complete sparse tree
     * and a descendant list for every ancestor on every upload frame.
     */
    private static final class Plan {
        private final List<LodNodeKey> direct = new ArrayList<>();
        private final List<Transition> splits;
        private final List<Transition> merges;

        Plan(Set<LodNodeKey> desired, Set<LodNodeKey> previous) {
            Map<LodNodeKey, Transition> splitByParent = new HashMap<>();
            Map<LodNodeKey, Transition> mergeByParent = new HashMap<>();
            for (LodNodeKey old : previous) {
                if (desired.contains(old)) continue;
                LodNodeKey parent = ancestorIn(old, desired);
                if (parent == null) splitByParent.put(old, new Transition(old));
                else mergeByParent.computeIfAbsent(parent, Transition::new).children.add(old);
            }
            for (LodNodeKey key : desired) {
                if (mergeByParent.containsKey(key)) continue;
                LodNodeKey parent = ancestorIn(key, splitByParent.keySet());
                if (parent == null) direct.add(key);
                else {
                    Transition split = splitByParent.get(parent);
                    split.children.add(key);
                    split.volume += key.volumeSections();
                }
            }
            splits = splitByParent.values().stream().filter(split -> !split.children.isEmpty()).toList();
            merges = List.copyOf(mergeByParent.values());
        }

        Set<LodNodeKey> resolve(Set<LodNodeKey> ready) {
            Set<LodNodeKey> result = new HashSet<>();
            addReady(direct, ready, result);
            for (Transition merge : merges) {
                if (ready.contains(merge.parent)) result.add(merge.parent);
                else addReady(merge.children, ready, result);
            }
            for (Transition split : splits) {
                // Volumes suffice because desired is an antichain inside this
                // parent. Missing octants never count as complete coverage.
                if (ready.contains(split.parent) && (split.volume != split.parent.volumeSections()
                        || !ready.containsAll(split.children))) result.add(split.parent);
                else addReady(split.children, ready, result);
            }
            return Set.copyOf(result);
        }
    }

    private static final class Transition {
        final LodNodeKey parent;
        final List<LodNodeKey> children = new ArrayList<>();
        long volume;
        Transition(LodNodeKey parent) { this.parent = parent; }
    }

    private static LodNodeKey ancestorIn(LodNodeKey key, Set<LodNodeKey> nodes) {
        if (nodes.isEmpty()) return null;
        while (key.level() < GpuHierarchy.ROOT_LEVEL) {
            key = key.parent();
            if (nodes.contains(key)) return key;
        }
        return null;
    }

    private static void addReady(List<LodNodeKey> keys, Set<LodNodeKey> ready, Set<LodNodeKey> result) {
        for (LodNodeKey key : keys) if (ready.contains(key)) result.add(key);
    }
}
