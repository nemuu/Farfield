package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;

/** Camera-independent topology and stable-slot incremental node/part tables. */
final class GpuHierarchy {
    static final int ROOT_LEVEL = dev.farfield.lod.hierarchy.HierarchyStorage.DEFAULT_MAX_LEVEL;
    static final int READY = 1, ON_DISK = 2, HAS_READY_DESCENDANT = 4;
    record Node(LodNodeKey key, List<Integer> children, int firstPart, int partCount,
                int flags, int childrenReady) {}
    record Topology(List<Node> nodes, Map<LodNodeKey, Integer> indices, List<Integer> roots,
                    List<Integer> partIndices, List<LodNodeKey> keys) {}

    record Changes(BitSet nodes, BitSet parts, BitSet roots) {
        boolean empty() { return nodes.isEmpty() && parts.isEmpty() && roots.isEmpty(); }
    }

    /**
     * Only anchor membership deltas touch the tree. Stable node IDs and per-node
     * part ranges make unrelated geometry independent of candidate ordering.
     * Consumers must retain their own submitted ID-to-key view until their fence
     * completes: freed CPU slots may already name a different node meanwhile.
     */
    static final class Persistent {
        static final int MAX_NODES = 262144, MAX_PARTS = 8_388_608;
        private static final Comparator<LodNodeKey> ORDER = Comparator.comparingInt(LodNodeKey::level).reversed()
                .thenComparingInt(LodNodeKey::x).thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z);
        private static final class Entry {
            final LodNodeKey key;
            final int id;
            int references, coverage, firstPart, capacity;
            List<Integer> parts = List.of();
            Node record;
            Entry(LodNodeKey key, int id) { this.key=key; this.id=id; }
        }
        private final Map<LodNodeKey, Entry> entries = new HashMap<>();
        private final ArrayList<Entry> slots = new ArrayList<>();
        private final TreeSet<Integer> freeIds = new TreeSet<>();
        private final ArrayList<Integer> roots = new ArrayList<>();
        private final Map<Integer,Integer> rootPositions = new HashMap<>();
        private final TreeMap<Integer,Integer> freeParts = new TreeMap<>();
        private int[] parts = new int[64];
        private int partSpan;
        private Set<LodNodeKey> ready=Set.of(), known=Set.of();
        private Set<LodNodeKey> partOwners=Set.of();

        Changes update(Set<LodNodeKey> resident, Set<LodNodeKey> disk, List<LodNodeKey> partNodes) {
            return update(resident,disk,partNodes,true,true,true);
        }
        Changes update(Set<LodNodeKey> resident, Set<LodNodeKey> disk, List<LodNodeKey> partNodes,
                       boolean readyChanged, boolean diskChanged, boolean partsChanged) {
            Set<LodNodeKey> changedMembership=new HashSet<>();
            if(readyChanged) symmetricDifference(ready,resident,changedMembership);
            if(diskChanged) symmetricDifference(known,disk,changedMembership);
            Map<LodNodeKey,Integer> refs=new HashMap<>(), coverage=readyChanged?deltas(ready,resident):Map.of();
            for(var key:changedMembership) {
                boolean before=ready.contains(key)||known.contains(key);
                boolean after=resident.contains(key)||disk.contains(key);
                if(before!=after) pathDelta(refs,key,after?1:-1);
            }
            Map<LodNodeKey,List<Integer>> grouped=new HashMap<>();
            if(partsChanged) for(int i=0;i<partNodes.size();i++) {
                var key=partNodes.get(i);
                if(!resident.contains(key)) throw new IllegalArgumentException("GPU geometry must belong to a ready node");
                grouped.computeIfAbsent(key,unused->new ArrayList<>()).add(i);
            }
            int nextSize=entries.size();
            for(var delta:refs.entrySet()) {
                Entry previous=entries.get(delta.getKey());
                int before=previous==null?0:previous.references, after=before+delta.getValue();
                if(before==0 && after>0) nextSize++;
                else if(before>0 && after==0) nextSize--;
            }
            if(nextSize>MAX_NODES) throw new IllegalArgumentException("GPU node table exceeds 262144 nodes");
            Changes changes=new Changes(new BitSet(),new BitSet(),new BitSet());
            Set<LodNodeKey> affected=new HashSet<>(refs.keySet()); affected.addAll(coverage.keySet());
            affected.addAll(changedMembership);
            // Remove first so an equally sized replacement forest needs no transient growth.
            for(var delta:refs.entrySet()) {
                Entry entry=entries.get(delta.getKey());
                if(entry!=null && entry.references+delta.getValue()==0) {
                    entries.remove(entry.key); slots.set(entry.id,null); freeIds.add(entry.id); changes.nodes.set(entry.id);
                    releaseParts(entry.firstPart,entry.capacity);
                    if(entry.key.level()==ROOT_LEVEL) removeRoot(entry.id,changes.roots);
                }
            }
            for(var key:refs.keySet().stream().sorted(ORDER).toList()) {
                Entry entry=entries.get(key);
                if(entry==null && refs.get(key)>0) {
                    int id=freeIds.isEmpty()?slots.size():freeIds.pollFirst();
                    entry=new Entry(key,id); entries.put(key,entry);
                    if(id==slots.size()) slots.add(entry); else slots.set(id,entry);
                    if(key.level()==ROOT_LEVEL) { rootPositions.put(id,roots.size()); changes.roots.set(roots.size()); roots.add(id); }
                }
                if(entry!=null) entry.references+=refs.get(key);
            }
            while(!slots.isEmpty() && slots.getLast()==null) { freeIds.remove(slots.size()-1); slots.removeLast(); }
            for(var delta:coverage.entrySet()) {
                Entry entry=entries.get(delta.getKey()); if(entry!=null) entry.coverage+=delta.getValue();
            }
            Set<LodNodeKey> changedOwners=partsChanged?new HashSet<>(partOwners):Set.of();
            if(partsChanged)changedOwners.addAll(grouped.keySet());
            for(var owner:changedOwners) {
                Entry entry=entries.get(owner); if(entry==null) continue;
                List<Integer> next=grouped.getOrDefault(entry.key,List.of());
                if(entry.parts.equals(next)) continue;
                affected.add(entry.key);
                boolean allocated=next.size()>entry.capacity || next.isEmpty();
                if(allocated) {
                    releaseParts(entry.firstPart,entry.capacity);
                    entry.capacity=next.isEmpty()?0:Integer.highestOneBit(next.size()-1)<<1;
                    if(next.size()==1) entry.capacity=1;
                    entry.firstPart=allocateParts(entry.capacity);
                }
                for(int i=0;i<next.size();i++) {
                    int position=entry.firstPart+i, value=next.get(i);
                    // Newly allocated records must be written even if their integer happens
                    // to equal old/free storage in another frame slot.
                    if(allocated || i>=entry.parts.size() || parts[position]!=value) changes.parts.set(position);
                    parts[position]=value;
                }
                entry.parts=List.copyOf(next);
            }
            if(partsChanged)partOwners=Set.copyOf(grouped.keySet());
            if(readyChanged)ready=Set.copyOf(resident);
            if(diskChanged)known=Set.copyOf(disk);
            for(var key:affected) {
                Entry entry=entries.get(key); if(entry==null) continue;
                List<Integer> children=new ArrayList<>(8); int mask=0;
                if(key.level()>0) {
                    var childKeys=key.children();
                    for(int i=0;i<8;i++) {
                        Entry child=entries.get(childKeys.get(i)); children.add(child==null?-1:child.id);
                        if(resident.contains(childKeys.get(i))) mask|=1<<i;
                    }
                } else for(int i=0;i<8;i++) children.add(-1);
                int flags=(resident.contains(key)?READY:0)|(disk.contains(key)?ON_DISK:0)|(entry.coverage>0?HAS_READY_DESCENDANT:0);
                Node record=new Node(key,List.copyOf(children),entry.firstPart,entry.parts.size(),flags,mask);
                if(!record.equals(entry.record)) { entry.record=record; changes.nodes.set(entry.id); }
            }
            return changes;
        }
        private static void symmetricDifference(Set<LodNodeKey> previous,Set<LodNodeKey> next,Set<LodNodeKey> result) {
            for(var key:previous) if(!next.contains(key)) result.add(key);
            for(var key:next) if(!previous.contains(key)) result.add(key);
        }
        private static Map<LodNodeKey,Integer> deltas(Set<LodNodeKey> previous,Set<LodNodeKey> next) {
            Map<LodNodeKey,Integer> result=new HashMap<>();
            for(var key:previous) if(!next.contains(key)) pathDelta(result,key,-1);
            for(var key:next) if(!previous.contains(key)) pathDelta(result,key,1);
            // Keep zero deltas: a child replacement can change the parent's links
            // while its total descendant count remains unchanged.
            return result;
        }
        private static void pathDelta(Map<LodNodeKey,Integer> into,LodNodeKey key,int delta) {
            if(key.level()>ROOT_LEVEL) throw new IllegalArgumentException("Unsupported GPU hierarchy level");
            while(true) { into.merge(key,delta,Integer::sum); if(key.level()==ROOT_LEVEL) break; key=key.parent(); }
        }
        private void removeRoot(int id,BitSet dirty) {
            int position=rootPositions.remove(id), last=roots.removeLast();
            if(position<roots.size()) { roots.set(position,last); rootPositions.put(last,position); dirty.set(position); }
        }
        private int allocateParts(int count) {
            if(count==0) return 0;
            for(var range:freeParts.entrySet()) if(range.getValue()>=count) {
                int offset=range.getKey(), size=range.getValue(); freeParts.remove(offset);
                if(size>count) freeParts.put(offset+count,size-count);
                return offset;
            }
            if((long)partSpan+count>MAX_PARTS) throw new IllegalArgumentException("GPU part table exceeds safe capacity");
            int offset=partSpan; partSpan+=count;
            if(parts.length<partSpan) parts=Arrays.copyOf(parts,Integer.highestOneBit(partSpan-1)<<1);
            return offset;
        }
        private void releaseParts(int offset,int count) {
            if(count==0) return;
            var lower=freeParts.lowerEntry(offset);
            if(lower!=null && lower.getKey()+lower.getValue()==offset) { offset=lower.getKey(); count+=lower.getValue(); freeParts.remove(lower.getKey()); }
            var upper=freeParts.ceilingEntry(offset);
            if(upper!=null && offset+count==upper.getKey()) { count+=upper.getValue(); freeParts.remove(upper.getKey()); }
            if(offset+count==partSpan) partSpan=offset; else freeParts.put(offset,count);
        }
        Node node(int id) { Entry entry=id<slots.size()?slots.get(id):null; return entry==null?null:entry.record; }
        LodNodeKey key(int id) { Node node=node(id); return node==null?null:node.key(); }
        int id(LodNodeKey key) { Entry entry=entries.get(key); return entry==null?-1:entry.id; }
        int nodeSpan() { return slots.size(); }
        int nodeCount() { return entries.size(); }
        int partSpan() { return partSpan; }
        int part(int index) { return parts[index]; }
        int rootCount() { return roots.size(); }
        int root(int index) { return roots.get(index); }
    }

    static Topology build(Set<LodNodeKey> resident, Set<LodNodeKey> knownDisk, List<LodNodeKey> partNodes) {
        Set<LodNodeKey> all = new HashSet<>(knownDisk);
        all.addAll(resident);
        for (LodNodeKey key : List.copyOf(all)) {
            if (key.level() > ROOT_LEVEL) throw new IllegalArgumentException("Unsupported GPU hierarchy level");
            while (key.level() < ROOT_LEVEL) { key = key.parent(); all.add(key); }
        }
        List<LodNodeKey> keys = all.stream().sorted(Comparator.comparingInt(LodNodeKey::level).reversed()
                .thenComparingInt(LodNodeKey::x).thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z)).toList();
        if (keys.size() > 262144) throw new IllegalArgumentException("GPU node table exceeds 262144 nodes");
        Map<LodNodeKey, Integer> indices = new HashMap<>();
        Map<LodNodeKey, List<Integer>> parts = new HashMap<>();
        for (int i = 0; i < keys.size(); i++) indices.put(keys.get(i), i);
        for (int i = 0; i < partNodes.size(); i++) parts.computeIfAbsent(partNodes.get(i), unused -> new ArrayList<>()).add(i);
        Set<LodNodeKey> hasCoverage = new HashSet<>(resident);
        for (LodNodeKey key : resident) while (key.level() < ROOT_LEVEL) { key = key.parent(); hasCoverage.add(key); }
        List<Node> nodes = new ArrayList<>();
        List<Integer> roots = new ArrayList<>(), partIndices = new ArrayList<>();
        for (LodNodeKey key : keys) {
            List<Integer> children = new ArrayList<>(8);
            int mask = 0;
            if (key.level() > 0) {
                List<LodNodeKey> childKeys = key.children();
                for (int i = 0; i < 8; i++) {
                    children.add(indices.getOrDefault(childKeys.get(i), -1));
                    if (resident.contains(childKeys.get(i))) mask |= 1 << i;
                }
            } else for (int i = 0; i < 8; i++) children.add(-1);
            List<Integer> nodeParts = parts.getOrDefault(key, List.of());
            int offset = partIndices.size();
            partIndices.addAll(nodeParts);
            int flags = (resident.contains(key) ? READY : 0) | (knownDisk.contains(key) ? ON_DISK : 0)
                    | (hasCoverage.contains(key) ? HAS_READY_DESCENDANT : 0);
            nodes.add(new Node(key, List.copyOf(children), offset, nodeParts.size(), flags, mask));
            if (key.level() == ROOT_LEVEL) roots.add(indices.get(key));
        }
        return new Topology(List.copyOf(nodes), Map.copyOf(indices), List.copyOf(roots), List.copyOf(partIndices), keys);
    }
}
