package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.util.*;

/** Camera-independent topology and stable-slot incremental node/part tables. */
final class GpuHierarchy {
    static final int ROOT_LEVEL = dev.farfield.lod.hierarchy.HierarchyStorage.DEFAULT_MAX_LEVEL;
    static final int READY = 1, ON_DISK = 2, HAS_READY_DESCENDANT = 4, TERMINAL_EMPTY = 8, UNDERLAY = 16;
    /** farfield.meshGroups: this leaf draws its whole 32³ group; traversal culls it with the doubled box. */
    static final int GROUP_OWNER = 32;
    private static final List<Integer> LEAF_CHILDREN=List.of(-1,-1,-1,-1,-1,-1,-1,-1);
    record Node(LodNodeKey key, List<Integer> children, int firstPart, int partCount,
                int flags, int childrenReady, long historyVersion) {
        Node(LodNodeKey key,List<Integer> children,int firstPart,int partCount,int flags,int childrenReady){
            this(key,children,firstPart,partCount,flags,childrenReady,1);
        }
        // GPU area selection no longer consumes reduction-loss metadata. Use
        // those bits and the unused coverage bits for a 48-bit lifetime token,
        // without increasing the 64-byte node or 48-byte history ABI.
        int gpuFlags(){return (flags&255)|((int)historyVersion<<8);}
        int gpuCoverage(){return childrenReady|((int)(historyVersion>>>24)<<8);}
    }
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
        static final int NODE_ID_BITS=21, MAX_NODES = 1<<NODE_ID_BITS, MAX_PARTS = 8_388_608;
        private static final Comparator<LodNodeKey> ORDER = Comparator.comparingInt(LodNodeKey::level).reversed()
                .thenComparingInt(LodNodeKey::x).thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z);
        private static final class Entry {
            final LodNodeKey key;
            final int id;
            int references, coverage, firstPart, capacity, errorCode;
            boolean isReady, onDisk, terminalEmpty, underlay;
            List<Integer> parts = List.of();
            Node record;
            Entry(LodNodeKey key, int id) { this.key=key; this.id=id; }
        }
        private static final class EntryMap {
            private final Long2ObjectOpenHashMap<Entry> packed = new Long2ObjectOpenHashMap<>(1024);
            private HashMap<LodNodeKey, Entry> unpacked;
            int size() { return packed.size() + (unpacked == null ? 0 : unpacked.size()); }
            Entry get(LodNodeKey key) {
                long p = key.packed();
                if (p != LodNodeKey.UNPACKED) return packed.get(p);
                return unpacked == null ? null : unpacked.get(key);
            }
            void put(LodNodeKey key, Entry entry) {
                long p = key.packed();
                if (p != LodNodeKey.UNPACKED) { packed.put(p, entry); return; }
                if (unpacked == null) unpacked = new HashMap<>(4);
                unpacked.put(key, entry);
            }
            void remove(LodNodeKey key) {
                long p = key.packed();
                if (p != LodNodeKey.UNPACKED) { packed.remove(p); return; }
                if (unpacked != null) unpacked.remove(key);
            }
        }
        private final EntryMap entries = new EntryMap();
        private final ArrayList<Entry> slots = new ArrayList<>();
        private final TreeSet<Integer> freeIds = new TreeSet<>();
        private final ArrayList<Integer> roots = new ArrayList<>();
        private final Map<Integer,Integer> rootPositions = new HashMap<>();
        private final TreeMap<Integer,Integer> freeParts = new TreeMap<>();
        private int[] parts = new int[64];
        private int partSpan;
        private Set<LodNodeKey> ready=Set.of(), known=Set.of();
        private PersistentEmptyMap emptyReady=PersistentEmptyMap.EMPTY;
        private final dev.farfield.lod.selection.SubtreeCoverage coverageProof=new dev.farfield.lod.selection.SubtreeCoverage(ROOT_LEVEL,dev.farfield.lod.selection.StreamingWindow.MAX_KNOWN_NODES);
        private Set<LodNodeKey> partOwners=Set.of();
        private SceneMap<LodNodeKey,List<Integer>> sceneOwners=SceneMap.empty();
        private SceneSet<LodNodeKey> terminalEmpty=SceneSet.empty(), underlayKeys=SceneSet.empty();
        private long historySequence;
        private long nextHistoryVersion(){
            if(historySequence==0xffffffffffffL)throw new IllegalStateException("GPU history lifetime exhausted");
            return ++historySequence;
        }

        Changes update(SceneSet<LodNodeKey> resident, SceneSet<LodNodeKey> disk,
                       SceneMap<LodNodeKey,List<Integer>> owners) {
            return update(resident, emptyReady, disk, owners);
        }

        Changes update(SceneSet<LodNodeKey> resident, PersistentEmptyMap empty, SceneSet<LodNodeKey> disk,
                       SceneMap<LodNodeKey,List<Integer>> owners) {
            Set<LodNodeKey> changed=new ObjectOpenHashSet<>();
            Set<LodNodeKey> flagUpdated=new ObjectOpenHashSet<>();
            PersistentEmptyMap prevEmpty=emptyReady;
            resident.changesFrom(SceneSet.copyOf(ready),(key,present)->changed.add(key));
            if(empty!=prevEmpty) {
                empty.changesFrom(prevEmpty,
                        (pk,oldF,newF)->{
                            var key=LodNodeKey.unpack(pk);
                            if((oldF==0)!=(newF==0))changed.add(key);
                            else flagUpdated.add(key);
                        },
                        (key,oldF,newF)->{
                            if((oldF==0)!=(newF==0))changed.add(key);
                            else flagUpdated.add(key);
                        });
            }
            disk.changesFrom(SceneSet.copyOf(known),(key,present)->changed.add(key));
            Map<LodNodeKey,List<Integer>> parts=new Object2ObjectOpenHashMap<>();
            owners.changesFrom(sceneOwners,(key,value)->parts.put(key,value==null?List.of():value));
            var result=apply(resident,empty,disk,changed,flagUpdated,parts);
            sceneOwners=owners;
            return result;
        }

        Changes update(Set<LodNodeKey> resident, Set<LodNodeKey> disk, List<LodNodeKey> partNodes) {
            return update(resident,disk,partNodes,true,true,true);
        }
        Changes update(Set<LodNodeKey> resident, Set<LodNodeKey> disk, List<LodNodeKey> partNodes,
                       boolean readyChanged, boolean diskChanged, boolean partsChanged) {
            // A mesh replacement changes geometry, not its ready token. Avoid
            // generating membership deltas and copies for those revisions.
            readyChanged = readyChanged && ready!=resident;
            diskChanged = diskChanged && known!=disk;
            Set<LodNodeKey> changedMembership=new ObjectOpenHashSet<>();
            if(readyChanged) symmetricDifference(ready,resident,changedMembership);
            if(diskChanged) symmetricDifference(known,disk,changedMembership);
            Map<LodNodeKey,List<Integer>> grouped=new Object2ObjectOpenHashMap<>();
            if(partsChanged) {
                for(var owner:partOwners)grouped.put(owner,new ArrayList<>());
                for(int i=0;i<partNodes.size();i++) {
                    var key=partNodes.get(i);
                    if(!resident.contains(key)) throw new IllegalArgumentException("GPU geometry must belong to a ready node");
                    grouped.computeIfAbsent(key,unused->new ArrayList<>()).add(i);
                }
                partOwners=Set.copyOf(partNodes);
            }
            return apply(resident,emptyReady,disk,changedMembership,Set.of(),grouped);
        }
        private Changes apply(Set<LodNodeKey> resident,PersistentEmptyMap nextEmpty,Set<LodNodeKey> disk,
                              Set<LodNodeKey> changedMembership,Set<LodNodeKey> flagUpdated,Map<LodNodeKey,List<Integer>> grouped) {
            PersistentEmptyMap prevEmpty=emptyReady;
            Object2IntOpenHashMap<LodNodeKey> refs=new Object2IntOpenHashMap<>(), coverage=new Object2IntOpenHashMap<>();
            ArrayList<LodNodeKey> covAdded=null, covRemoved=null;
            for(var key:changedMembership) {
                Entry existing=entries.get(key);
                boolean wasReady=existing!=null?existing.isReady:(ready.contains(key)||prevEmpty.contains(key));
                boolean wasOnDisk=existing!=null?existing.onDisk:known.contains(key);
                byte ef=nextEmpty.get(key);
                boolean isEmpty=ef!=0;
                boolean isReady=resident.contains(key)||isEmpty, isOnDisk=disk.contains(key);
                if(existing!=null){
                    existing.isReady=isReady;existing.onDisk=isOnDisk;
                    existing.terminalEmpty=isEmpty||terminalEmpty.contains(key);
                    existing.underlay=PersistentEmptyMap.isUnderlay(ef)||underlayKeys.contains(key);
                }
                if (wasReady != isReady) {
                    pathDelta(coverage,key,isReady?1:-1);
                    if (isReady) { if (covAdded==null) covAdded=new ArrayList<>(); covAdded.add(key); }
                    else { if (covRemoved==null) covRemoved=new ArrayList<>(); covRemoved.add(key); }
                }
                boolean before=wasReady||wasOnDisk;
                boolean after=isReady||isOnDisk;
                if(before!=after) pathDelta(refs,key,after?1:-1);
            }
            for(var key:flagUpdated) {
                Entry existing=entries.get(key);
                if(existing!=null) {
                    byte ef=nextEmpty.get(key);
                    existing.terminalEmpty=(ef!=0)||terminalEmpty.contains(key);
                    existing.underlay=PersistentEmptyMap.isUnderlay(ef)||underlayKeys.contains(key);
                }
            }
            int nextSize=entries.size();
            for(var it=refs.object2IntEntrySet().fastIterator();it.hasNext();) {
                var delta=it.next();
                Entry previous=entries.get(delta.getKey());
                int before=previous==null?0:previous.references, after=before+delta.getIntValue();
                if(before==0 && after>0) nextSize++;
                else if(before>0 && after==0) nextSize--;
            }
            if(nextSize>MAX_NODES) throw new IllegalArgumentException("GPU node table exceeds "+MAX_NODES+" nodes");
            if(covAdded!=null) for(int i=0,n=covAdded.size();i<n;i++) coverageProof.set(covAdded.get(i),true);
            if(covRemoved!=null) for(int i=0,n=covRemoved.size();i<n;i++) coverageProof.set(covRemoved.get(i),false);
            Changes changes=new Changes(new BitSet(),new BitSet(),new BitSet());
            Set<LodNodeKey> affected=new ObjectOpenHashSet<>(refs.size()+coverage.size()+changedMembership.size()+flagUpdated.size());
            affected.addAll(refs.keySet()); affected.addAll(coverage.keySet());
            affected.addAll(changedMembership); affected.addAll(flagUpdated);
            // Remove first so an equally sized replacement forest needs no transient growth.
            for(var it=refs.object2IntEntrySet().fastIterator();it.hasNext();) {
                var delta=it.next();
                Entry entry=entries.get(delta.getKey());
                if(entry!=null && entry.references+delta.getIntValue()==0) {
                    entries.remove(entry.key); slots.set(entry.id,null); freeIds.add(entry.id); changes.nodes.set(entry.id);
                    releaseParts(entry.firstPart,entry.capacity);
                    if(entry.key.level()==ROOT_LEVEL) removeRoot(entry.id,changes.roots);
                }
            }
            ArrayList<LodNodeKey> toCreate=null;
            for(var it=refs.object2IntEntrySet().fastIterator();it.hasNext();) {
                var e=it.next();
                var key=e.getKey();
                int delta=e.getIntValue();
                Entry entry=entries.get(key);
                if(entry!=null) entry.references+=delta;
                else if(delta>0) {
                    if(toCreate==null) toCreate=new ArrayList<>(16);
                    toCreate.add(key);
                }
            }
            if(toCreate!=null) {
                if(toCreate.size()>1) toCreate.sort(ORDER);
                for(int i=0,n=toCreate.size();i<n;i++) {
                    var key=toCreate.get(i);
                    int id=freeIds.isEmpty()?slots.size():freeIds.pollFirst();
                    Entry entry=new Entry(key,id); entries.put(key,entry);
                    byte ef=nextEmpty.get(key);
                    entry.isReady=resident.contains(key)||ef!=0;
                    entry.onDisk=disk.contains(key);
                    // A slot recreated between two frames must not lose a flag whose set never changed.
                    entry.terminalEmpty=ef!=0||terminalEmpty.contains(key);
                    entry.underlay=PersistentEmptyMap.isUnderlay(ef)||underlayKeys.contains(key);
                    if(id==slots.size()) slots.add(entry); else slots.set(id,entry);
                    if(key.level()==ROOT_LEVEL) { rootPositions.put(id,roots.size()); changes.roots.set(roots.size()); roots.add(id); }
                    entry.references=refs.getInt(key);
                }
            }
            while(!slots.isEmpty() && slots.getLast()==null) { freeIds.remove(slots.size()-1); slots.removeLast(); }
            for(var it=coverage.object2IntEntrySet().fastIterator();it.hasNext();) {
                var delta=it.next();
                Entry entry=entries.get(delta.getKey()); if(entry!=null) entry.coverage+=delta.getIntValue();
            }
            for(var owner:grouped.keySet()) {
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
            ready=resident instanceof SceneSet<?>?resident:Set.copyOf(resident);
            emptyReady=nextEmpty;
            known=disk instanceof SceneSet<?>?disk:Set.copyOf(disk);
            for(var key:affected) {
                Entry entry=entries.get(key); if(entry==null) continue;
                List<Integer> children=LEAF_CHILDREN; int mask=0;
                if(key.level()>0) {
                    children=new ArrayList<>(8);
                    var childKeys=key.children();
                    for(int i=0;i<8;i++) {
                        Entry child=entries.get(childKeys.get(i)); children.add(child==null?-1:child.id);
                        // Covered children are ready or have ready descendants, so their path refs keep an entry.
                        if(child!=null&&coverageProof.covers(childKeys.get(i))) mask|=1<<i;
                    }
                    children=List.copyOf(children);
                }
                int flags=(entry.isReady?READY:0)|(entry.onDisk?ON_DISK:0)|(entry.coverage>0?HAS_READY_DESCENDANT:0)
                        |(entry.terminalEmpty?TERMINAL_EMPTY:0)|(entry.underlay?UNDERLAY:0)|(dev.farfield.lod.MeshGroups.isOwner(key)?GROUP_OWNER:0)|(entry.errorCode<<8);
                // Invalidate a completed cut when coverage is lost, even if this
                // node is offscreen throughout the eviction and later refill.
                // Adding finer coverage or moving unrelated part slots is safe.
                Node old=entry.record;
                long historyVersion=old==null?nextHistoryVersion():old.historyVersion();
                if(old!=null&&(((old.childrenReady()&~mask)!=0)||((old.flags()&READY)!=0&&(flags&READY)==0)))
                    historyVersion=nextHistoryVersion();
                Node record=new Node(key,children,entry.firstPart,entry.parts.size(),flags,mask,historyVersion);
                if(!record.equals(entry.record)) { entry.record=record; changes.nodes.set(entry.id); }
            }
            return changes;
        }
        void error(LodNodeKey key,int code,Changes changes){
            if(code<0||code>dev.farfield.lod.selection.ContentLod.MAX_CODE)throw new IllegalArgumentException("Invalid content error code");
            Entry e=entries.get(key);if(e==null||e.errorCode==code)return;
            e.errorCode=code;var n=e.record;
            e.record=new Node(n.key(),n.children(),n.firstPart(),n.partCount(),(n.flags()&255)|(code<<8),n.childrenReady(),n.historyVersion());
            changes.nodes().set(e.id);
        }
        void terminalEmpty(SceneSet<LodNodeKey> next,Changes changes){
            next.changesFrom(terminalEmpty,(key,present)->{
                Entry e=entries.get(key);if(e==null)return;
                e.terminalEmpty=present||emptyReady.contains(key);var n=e.record;
                e.record=new Node(n.key(),n.children(),n.firstPart(),n.partCount(),
                        (n.flags()&~TERMINAL_EMPTY)|(e.terminalEmpty?TERMINAL_EMPTY:0),n.childrenReady(),n.historyVersion());
                changes.nodes().set(e.id);
            });
            terminalEmpty=next;
        }
        /** Estimates drawn together with their ready descendants while their subtree is incomplete. */
        void underlay(SceneSet<LodNodeKey> next,Changes changes){
            next.changesFrom(underlayKeys,(key,present)->{
                Entry e=entries.get(key);if(e==null)return;
                e.underlay=present||PersistentEmptyMap.isUnderlay(emptyReady.get(key));var n=e.record;
                e.record=new Node(n.key(),n.children(),n.firstPart(),n.partCount(),
                        (n.flags()&~UNDERLAY)|(e.underlay?UNDERLAY:0),n.childrenReady(),n.historyVersion());
                changes.nodes().set(e.id);
            });
            underlayKeys=next;
        }
        private static void symmetricDifference(Set<LodNodeKey> previous,Set<LodNodeKey> next,Set<LodNodeKey> result) {
            for(var key:previous) if(!next.contains(key)) result.add(key);
            for(var key:next) if(!previous.contains(key)) result.add(key);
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
        /** The disk membership the table currently reflects. */
        Set<LodNodeKey> known() { return known; }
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
        if (keys.size() > Persistent.MAX_NODES) throw new IllegalArgumentException("GPU node table exceeds "+Persistent.MAX_NODES+" nodes");
        Map<LodNodeKey, Integer> indices = new HashMap<>();
        Map<LodNodeKey, List<Integer>> parts = new HashMap<>();
        for (int i = 0; i < keys.size(); i++) indices.put(keys.get(i), i);
        for (int i = 0; i < partNodes.size(); i++) parts.computeIfAbsent(partNodes.get(i), unused -> new ArrayList<>()).add(i);
        Set<LodNodeKey> hasCoverage = new HashSet<>(resident);
        var coverageProof=new dev.farfield.lod.selection.SubtreeCoverage(ROOT_LEVEL);coverageProof.replace(resident);
        for (LodNodeKey key : resident) while (key.level() < ROOT_LEVEL) { key = key.parent(); hasCoverage.add(key); }
        List<Node> nodes = new ArrayList<>();
        List<Integer> roots = new ArrayList<>(), partIndices = new ArrayList<>();
        for (LodNodeKey key : keys) {
            List<Integer> children = LEAF_CHILDREN;
            int mask = 0;
            if (key.level() > 0) {
                children = new ArrayList<>(8);
                List<LodNodeKey> childKeys = key.children();
                for (int i = 0; i < 8; i++) {
                    children.add(indices.getOrDefault(childKeys.get(i), -1));
                    if (coverageProof.covers(childKeys.get(i))) mask |= 1 << i;
                }
                children = List.copyOf(children);
            }
            List<Integer> nodeParts = parts.getOrDefault(key, List.of());
            int offset = partIndices.size();
            partIndices.addAll(nodeParts);
            int flags = (resident.contains(key) ? READY : 0) | (knownDisk.contains(key) ? ON_DISK : 0)
                    | (hasCoverage.contains(key) ? HAS_READY_DESCENDANT : 0) | (dev.farfield.lod.MeshGroups.isOwner(key) ? GROUP_OWNER : 0);
            nodes.add(new Node(key, children, offset, nodeParts.size(), flags, mask));
            if (key.level() == ROOT_LEVEL) roots.add(indices.get(key));
        }
        return new Topology(List.copyOf(nodes), Map.copyOf(indices), List.copyOf(roots), List.copyOf(partIndices), keys);
    }
}
