package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;

/** Sparse XYZ cut: unknown octants never satisfy complete coverage. */
public final class HierarchySelector {
    private HierarchySelector() {}
    public record View(double x, double y, double z, int nearChunks, int distanceChunks, int maxLevel) {
        public View {
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z) || nearChunks < 0
                    || distanceChunks < 1 || distanceChunks > 2048 || maxLevel < 0 || maxLevel > 8)
                throw new IllegalArgumentException("Invalid hierarchy selection view");
        }
    }
    public record Cuts(Set<LodNodeKey> desired,Set<LodNodeKey> streaming,Set<LodNodeKey> coarse) {}
    /** Immutable spatial membership tree. Snapshots share every unchanged branch. */
    private static final class CutNode {
        final LodNodeKey key;final boolean selected;final CutNode[] children;final int size;
        CutNode(LodNodeKey key,boolean selected,CutNode[] children){
            this.key=key;this.selected=selected;this.children=children;int count=selected?1:0;
            if(children!=null)for(var child:children)if(child!=null)count+=child.size;size=count;
        }
    }
    /**
     * Shares an equal previous node. {@code children} may be a reused scratch array: a new node keeps
     * its own copy. Fixed arity avoids a varargs array per call on the selection path.
     */
    private static CutNode cut(LodNodeKey key,boolean selected,CutNode[] children,CutNode a,CutNode b,CutNode c){
        boolean any=selected;if(children!=null)for(var child:children)any|=child!=null;
        if(!any)return null;
        if(same(a,selected,children))return a;if(same(b,selected,children))return b;if(same(c,selected,children))return c;
        return new CutNode(key,selected,children==null?null:children.clone());
    }
    private static boolean same(CutNode node,boolean selected,CutNode[] children){
        return node!=null&&node.selected==selected&&Arrays.equals(node.children,children);
    }
    /** Per-thread scratch child arrays, one set per level: selection recursion holds one set per level at a time. */
    private static final ThreadLocal<CutNode[][]> SCRATCH=ThreadLocal.withInitial(()->new CutNode[(LodNodeKey.MAX_LEVEL+1)*5][8]);
    private static CutNode[] scratch(int level,int slot){var array=SCRATCH.get()[level*5+slot];Arrays.fill(array,null);return array;}
    private static final class CutSet extends AbstractSet<LodNodeKey> implements IncrementalSet<LodNodeKey> {
        final Map<LodNodeKey,CutNode> roots;final int maxLevel,size;
        CutSet(Map<LodNodeKey,CutNode> roots,int maxLevel){this.roots=Map.copyOf(roots);this.maxLevel=maxLevel;int count=0;for(var root:roots.values())count+=root.size;size=count;}
        @Override public int size(){return size;}
        @Override public void changesFrom(Set<LodNodeKey> previous,java.util.function.BiConsumer<LodNodeKey,Boolean> change){HierarchySelector.changes(previous,this,change);}
        @Override public boolean contains(Object value){
            if(!(value instanceof LodNodeKey key))return false;var node=node(key);return node!=null&&node.selected;
        }
        private CutNode node(LodNodeKey key){
            if(key.level()>maxLevel)return null;
            int shift=maxLevel-key.level();var node=roots.get(new LodNodeKey(maxLevel,key.x()>>shift,key.y()>>shift,key.z()>>shift));
            for(int level=maxLevel;node!=null;level--){
                if(level==key.level())return node;
                int bits=level-key.level()-1,octant=((key.x()>>bits)&1)|(((key.z()>>bits)&1)<<1)|(((key.y()>>bits)&1)<<2);
                node=node.children==null?null:node.children[octant];
            }
            return null;
        }
        @Override public Iterator<LodNodeKey> iterator(){
            return new Iterator<>(){
                final ArrayDeque<CutNode> pending=new ArrayDeque<>(roots.values());LodNodeKey next;
                {advance();}
                private void advance(){next=null;while(!pending.isEmpty()){
                    var node=pending.pop();if(node.children!=null)for(int i=7;i>=0;i--)if(node.children[i]!=null)pending.push(node.children[i]);
                    if(node.selected){next=node.key;return;}
                }}
                public boolean hasNext(){return next!=null;}
                public LodNodeKey next(){if(next==null)throw new NoSuchElementException();var result=next;advance();return result;}
            };
        }
    }
    public static void forEachUnder(Set<LodNodeKey> source,LodNodeKey parent,java.util.function.Consumer<LodNodeKey> visitor){
        if(source instanceof CutSet tree){
            if(parent.level()<=tree.maxLevel)walkCut(tree.node(parent),visitor);
            else for(var root:tree.roots.values())if(under(parent,root.key))walkCut(root,visitor);
        }else for(var key:source)if(under(parent,key))visitor.accept(key);
    }
    private static boolean under(LodNodeKey parent,LodNodeKey child){if(parent.level()<child.level())return false;int shift=parent.level()-child.level();return parent.x()==(child.x()>>shift)&&parent.y()==(child.y()>>shift)&&parent.z()==(child.z()>>shift);}
    private static void walkCut(CutNode node,java.util.function.Consumer<LodNodeKey> visitor){
        if(node==null)return;if(node.selected)visitor.accept(node.key);if(node.children!=null)for(var child:node.children)walkCut(child,visitor);
    }
    /** Delta enumeration stays proportional to changed branches for spatial snapshots. */
    public static void changes(Set<LodNodeKey> before,Set<LodNodeKey> after,java.util.function.BiConsumer<LodNodeKey,Boolean> change){
        if(before==after)return;
        if(before instanceof CutSet a&&after instanceof CutSet b&&a.maxLevel==b.maxLevel){
            var roots=new HashSet<>(a.roots.keySet());roots.addAll(b.roots.keySet());
            for(var key:roots)cutChanges(a.roots.get(key),b.roots.get(key),change);return;
        }
        for(var key:before)if(!after.contains(key))change.accept(key,false);
        for(var key:after)if(!before.contains(key))change.accept(key,true);
    }
    private static void cutChanges(CutNode before,CutNode after,java.util.function.BiConsumer<LodNodeKey,Boolean> change){
        if(before==after)return;
        boolean old=before!=null&&before.selected,now=after!=null&&after.selected;
        if(old!=now)change.accept(now?after.key:before.key,now);
        for(int i=0;i<8;i++){
            var a=before==null||before.children==null?null:before.children[i];var b=after==null||after.children==null?null:after.children[i];
            if(a!=null||b!=null)cutChanges(a,b,change);
        }
    }
    /** Persistent sparse tree. Selection follows links without constructing or hashing child keys. */
    public static final class Index {
        private final Map<LodNodeKey, Entry> entries;
        private final Set<Entry> roots = new HashSet<>();
        private final int maxLevel;
        private long revision;
        private View selectionView;private ScreenSpaceView selectionScreen;private long selectionEpoch,selectionNodes;
        private CutSet desiredSnapshot,streamSnapshot,coarseSnapshot;
        public Index(Set<LodNodeKey> nodes, int maxLevel) { this(nodes, maxLevel, 0); }
        /** {@code expectedEntries} (nodes plus their ancestors) sizes the entry table once for a large owner. */
        public Index(Set<LodNodeKey> nodes, int maxLevel, int expectedEntries) {
            if (maxLevel < 0 || maxLevel > LodNodeKey.MAX_LEVEL) throw new IllegalArgumentException("Invalid root level");
            entries = new HashMap<>(Math.max(16, (int) Math.min(1 << 30, Math.max(expectedEntries, nodes.size() * 2L) * 4L / 3 + 1)));
            this.maxLevel = maxLevel;
            for (var key : nodes) add(key);
            revision = 0;
        }
        public long revision() { return revision; }
        public long selectionNodes(){return selectionNodes;}
        public void invalidateSelection(LodNodeKey key){touch(entries.get(key));}
        private static void touch(Entry entry){for(;entry!=null;entry=entry.parent)entry.change++;}
        public Cuts selectIncremental(View view,ScreenSpaceView screen,java.util.function.ToIntFunction<LodNodeKey> code){
            if(view.maxLevel()!=maxLevel)throw new IllegalArgumentException("Index/view root levels differ");
            if(!view.equals(selectionView)||!(screen==selectionScreen||screen!=null&&screen.similar(selectionScreen))){selectionEpoch++;selectionView=view;selectionScreen=screen;}
            var wanted=new HashMap<LodNodeKey,CutNode>();var stream=new HashMap<LodNodeKey,CutNode>();var coarse=new HashMap<LodNodeKey,CutNode>();
            double radius=view.distanceChunks()*16.0;
            for(var root:roots)if(distance(root.key,view)<=radius*radius){
                var value=selection(root,view,screen,code);
                if(value.wanted!=null)wanted.put(root.key,value.wanted);
                if(value.stream!=null)stream.put(root.key,value.stream);
                if(value.coarse!=null)coarse.put(root.key,value.coarse);
            }
            desiredSnapshot=snapshot(desiredSnapshot,wanted);streamSnapshot=snapshot(streamSnapshot,stream);coarseSnapshot=snapshot(coarseSnapshot,coarse);
            return new Cuts(desiredSnapshot,streamSnapshot,coarseSnapshot);
        }
        private CutSet snapshot(CutSet previous,Map<LodNodeKey,CutNode> roots){return previous!=null&&previous.roots.equals(roots)?previous:new CutSet(roots,maxLevel);}
        private record Selection(CutNode wanted,CutNode closure,CutNode visible,CutNode stream,CutNode coarse,boolean complete) {}
        private Selection selection(Entry entry,View view,ScreenSpaceView screen,java.util.function.ToIntFunction<LodNodeKey> code){
            if(entry.selection!=null&&entry.selectionChange==entry.change&&entry.selectionEpoch==selectionEpoch)return entry.selection;
            selectionNodes++;var previous=entry.selection;var key=entry.key;
            boolean refine=screen==null?!prefersCoarse(key,view):screen.refine(key,code.applyAsInt(key));
            boolean visible=screen!=null&&screen.visible(key);
            var self=entry.available?cut(key,true,null,previous==null?null:previous.wanted,previous==null?null:previous.coarse,null):null;
            Selection result;
            if(entry.available&&(key.level()==0||!refine)){
                var shownSelf=visible?self:null;
                result=previous!=null&&previous.wanted==self&&previous.closure==self&&previous.visible==shownSelf&&previous.stream==self
                        &&previous.coarse==self&&previous.complete?previous:new Selection(self,self,shownSelf,self,self,true);
            }
            else{
                int level=key.level();
                CutNode[] wanted=level==0?null:scratch(level,0),closure=level==0?null:scratch(level,1),shown=level==0?null:scratch(level,2),coarse=level==0?null:scratch(level,3);
                boolean complete=key.level()>0;
                if(entry.children!=null)for(int i=0;i<8;i++){
                    var child=entry.children[i];if(child==null){complete=false;continue;}
                    var value=selection(child,view,screen,code);wanted[i]=value.wanted;closure[i]=value.closure;coarse[i]=value.coarse;
                    if(visible&&refine)shown[i]=value.visible;complete&=value.complete;
                }
                var desired=!complete&&entry.available?self:cut(key,false,wanted,previous==null?null:previous.wanted,null,null);
                var ancestors=!complete&&entry.available?self:cut(key,entry.available&&desired!=null,closure,desired,previous==null?null:previous.closure,null);
                var shownCut=visible?cut(key,entry.available,refine?shown:null,ancestors,desired,previous==null?null:previous.visible):null;
                var coarseCut=entry.available?self:cut(key,false,coarse,desired,ancestors,previous==null?null:previous.coarse);
                var streaming=merge(entry,ancestors,shownCut);
                boolean whole=entry.available||complete;
                // An unchanged result keeps the previous record, as unchanged cuts keep their nodes.
                result=previous!=null&&previous.wanted==desired&&previous.closure==ancestors&&previous.visible==shownCut
                        &&previous.stream==streaming&&previous.coarse==coarseCut&&previous.complete==whole
                        ?previous:new Selection(desired,ancestors,shownCut,streaming,coarseCut,whole);
            }
            entry.selection=result;entry.selectionChange=entry.change;entry.selectionEpoch=selectionEpoch;return result;
        }
        private CutNode merge(Entry entry,CutNode a,CutNode b){
            if(a==null)return b;if(b==null||a==b)return a;
            if(entry.mergeLeft==a&&entry.mergeRight==b)return entry.mergeResult;
            CutNode[] children=entry.key.level()==0?null:scratch(entry.key.level(),4);
            if(children!=null)for(int i=0;i<8;i++){
                var left=a.children==null?null:a.children[i];var right=b.children==null?null:b.children[i];
                if(left==null)children[i]=right;else if(right==null)children[i]=left;else children[i]=merge(entry.children[i],left,right);
            }
            var result=cut(entry.key,a.selected||b.selected,children,a,b,entry.mergeResult);
            entry.mergeLeft=a;entry.mergeRight=b;entry.mergeResult=result;return result;
        }
        /** Visit one changed branch without enumerating unrelated available nodes. */
        public void forEachAvailableUnder(LodNodeKey key,java.util.function.Consumer<LodNodeKey> visitor){
            availableUnder(entries.get(key),visitor);
        }
        private static void availableUnder(Entry entry,java.util.function.Consumer<LodNodeKey> visitor){
            if(entry==null)return;if(entry.available)visitor.accept(entry.key);
            if(entry.children!=null)for(var child:entry.children)availableUnder(child,visitor);
        }
        /** Reuse canonical parent keys already owned by this index. Missing source
         * entries may still have an indexed ancestor (e.g. a retained old GPU cut). */
        public void forEachAncestor(LodNodeKey key,long value,java.util.function.ObjLongConsumer<LodNodeKey> visitor){
            Entry entry=entries.get(key);
            if(entry!=null)entry=entry.parent;
            else while(key.level()<maxLevel){key=key.parent();entry=entries.get(key);if(entry!=null)break;}
            for(;entry!=null;entry=entry.parent)visitor.accept(entry.key,value);
        }
        public void addAvailableAncestors(Set<LodNodeKey> source,Set<LodNodeKey> into){
            for(var key:source){var entry=entries.get(key);if(entry==null)continue;
                for(entry=entry.parent;entry!=null;entry=entry.parent)if(entry.available)into.add(entry.key);
            }
        }
        public boolean coveredByAncestor(LodNodeKey key,Set<LodNodeKey> cut){
            var entry=entries.get(key);
            if(entry==null){for(;;key=key.parent()){if(cut.contains(key))return true;if(key.level()==maxLevel)return false;}}
            for(;entry!=null;entry=entry.parent)if(cut.contains(entry.key))return true;return false;
        }
        public void add(LodNodeKey key) {
            if (key.level() > maxLevel) throw new IllegalArgumentException("Node above index root level");
            Entry entry = entry(key);
            if (entry.available) return;
            entry.available = true;
            touch(entry);
            revision++;
        }
        public void remove(LodNodeKey key) {
            Entry entry = entries.get(key);
            if (entry == null || !entry.available) return;
            entry.available = false;
            touch(entry);
            revision++;
            while (entry != null && !entry.available && entry.childCount == 0) {
                entries.remove(entry.key);
                Entry parent = entry.parent;
                if (parent == null) roots.remove(entry);
                else {
                    parent.children[octant(entry.key)] = null;
                    parent.childCount--;
                }
                entry = parent;
            }
        }
        private Entry entry(LodNodeKey key) {
            Entry existing = entries.get(key);
            if (existing != null) return existing;
            Entry parent = key.level() == maxLevel ? null : entry(key.parent());
            Entry created = new Entry(key, parent);
            entries.put(key, created);
            if (parent == null) roots.add(created);
            else {
                parent.children[octant(key)] = created;
                parent.childCount++;
            }
            return created;
        }
        private static int octant(LodNodeKey key) { return (key.x() & 1) | ((key.z() & 1) << 1) | ((key.y() & 1) << 2); }
        private static final class Entry {
            final LodNodeKey key;
            final Entry parent;
            final Entry[] children;
            int childCount;
            boolean available;
            long change,selectionChange,selectionEpoch;Selection selection;
            CutNode mergeLeft,mergeRight,mergeResult;
            Entry(LodNodeKey key, Entry parent) {
                this.key = key; this.parent = parent;
                children = key.level() == 0 ? null : new Entry[8];
            }
        }
    }
    public static List<LodNodeKey> select(Set<LodNodeKey> available, View view) { return select(new Index(available, view.maxLevel()), view, false); }
    public static List<LodNodeKey> coarsestCover(Set<LodNodeKey> available, View view) { return select(new Index(available, view.maxLevel()), view, true); }
    public static List<LodNodeKey> select(Index index, View view) { return select(index, view, false); }
    /** Selection consumers that only need membership avoid sorting every node. */
    public static Set<LodNodeKey> selectSet(Index index, View view) { return Set.copyOf(select(index, view, false, false)); }
    /** Camera demand changes detail, never the complete sparse-cover rule. */
    public static Set<LodNodeKey> selectSet(Index index, View view,java.util.function.Predicate<LodNodeKey> refine) {
        return Set.copyOf(select(index,view,false,false,Objects.requireNonNull(refine)));
    }
    /** Immutable on purpose: consumers such as the scene input service Set.copyOf it again, which is then free. */
    public static Set<LodNodeKey> coarsestCoverSet(Index index, View view) { return Set.copyOf(select(index, view, true, false)); }
    /** Available refinements can load before sibling closure; this never asserts complete coverage. */
    public static void addVisibleRefinements(Index index,View view,java.util.function.Predicate<LodNodeKey> refine,
                                             java.util.function.Predicate<LodNodeKey> visible,Set<LodNodeKey> into){
        if(index.maxLevel!=view.maxLevel())throw new IllegalArgumentException("Index/view root levels differ");
        double radius=view.distanceChunks()*16.0;
        for(var root:index.roots)if(distance(root.key,view)<=radius*radius)addVisible(root,refine,visible,into);
    }
    private static void addVisible(Index.Entry entry,java.util.function.Predicate<LodNodeKey> refine,
                                   java.util.function.Predicate<LodNodeKey> visible,Set<LodNodeKey> into){
        if(entry==null||!visible.test(entry.key))return;
        if(entry.available)into.add(entry.key);
        if(entry.key.level()>0&&refine.test(entry.key))for(var child:entry.children)addVisible(child,refine,visible,into);
    }
    public static List<LodNodeKey> coarsestCover(Index index, View view) { return select(index, view, true); }
    private static List<LodNodeKey> select(Index index, View view, boolean coarsest) {
        return List.copyOf(select(index, view, coarsest, true));
    }
    private static List<LodNodeKey> select(Index index, View view, boolean coarsest, boolean ordered) {
        return select(index,view,coarsest,ordered,null);
    }
    private static List<LodNodeKey> select(Index index, View view, boolean coarsest, boolean ordered,
                                          java.util.function.Predicate<LodNodeKey> refine) {
        Objects.requireNonNull(view);
        if (index.maxLevel != view.maxLevel()) throw new IllegalArgumentException("Index/view root levels differ");
        var result = new ArrayList<LodNodeKey>();
        double radius = view.distanceChunks() * 16.0;
        for (var root : index.roots) if (distance(root.key, view) <= radius * radius)
            visit(root, view, result, coarsest,refine);
        if (ordered) result.sort(Comparator.comparingDouble((LodNodeKey key) -> distance(key, view))
                .thenComparing(Comparator.comparingInt(LodNodeKey::level).reversed())
                .thenComparingInt(LodNodeKey::x).thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z));
        return result;
    }
    public static boolean prefersCoarse(LodNodeKey key, View view) {
        if (key.level() == 0) return true;
        double threshold = Math.max(view.nearChunks() + 2, key.spanChunks() * 6) * 16.0;
        return distance(key, view) >= threshold * threshold;
    }
    private static double distance(LodNodeKey key, View view) { return key.distanceSquaredTo(view.x(), view.y(), view.z()); }
    private static boolean visit(Index.Entry entry, View view, ArrayList<LodNodeKey> result, boolean coarsest,
                                 java.util.function.Predicate<LodNodeKey> refine) {
        if (entry == null) return false;
        LodNodeKey key = entry.key;
        boolean present = entry.available;
        if (present && (key.level()==0 || coarsest || (refine==null?prefersCoarse(key,view):!refine.test(key)))) { result.add(key); return true; }
        if (key.level() == 0) return false;
        int first = result.size(); boolean complete = true;
        for (var child : entry.children) complete &= visit(child, view, result, coarsest,refine);
        if (!complete && present) { result.subList(first, result.size()).clear(); result.add(key); return true; }
        return complete;
    }
}
