package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

/** Budgeted octree expansion. Every admitted refinement contains all eight direct children. */
public final class RefinementPlanner {
    @FunctionalInterface public interface GroupPriority { double rank(LodNodeKey parent,long bytes); }
    public record Status(int sourceGroups,int budgetGroups,int missingChildren,int unavailableChildren,long fallbackBytes,long frontierBytes) {
        public static final Status EMPTY=new Status(0,0,0,0,0,0);
    }
    public record Plan(Set<LodNodeKey> targets,long bytes,int completeGroups,int deferredGroups,Set<LodNodeKey> sourceRequests,long coverageBytes,Set<LodNodeKey> sourceGaps,Status status) {
        public Plan(Set<LodNodeKey> targets,long bytes,int completeGroups,int deferredGroups,Set<LodNodeKey> sourceRequests,long coverageBytes,Set<LodNodeKey> sourceGaps){
            this(targets,bytes,completeGroups,deferredGroups,sourceRequests,coverageBytes,sourceGaps,new Status(0,deferredGroups,0,0,0,bytes));
        }
        public Plan(Set<LodNodeKey> targets,long bytes,int completeGroups,int deferredGroups,Set<LodNodeKey> sourceRequests,long coverageBytes){
            this(targets,bytes,completeGroups,deferredGroups,sourceRequests,coverageBytes,sourceRequests);
        }
    }
    private final int maxLevel;
    private final Map<LodNodeKey,Node> nodes=new HashMap<>();
    private final Set<Node> roots=new HashSet<>();
    private static final class Node {
        // Only parents (level > 0) have child insertions/removals. Leaves share the all-null table.
        private static final Node[] LEAF_CHILDREN=new Node[8];
        final LodNodeKey key;final Node parent;final Node[] children;
        long bytes=-1;int links,readyDescendants,retainedDescendants;boolean ready,retained;double rank,workRank;
        long change,wideChange,wideEpoch;int wideFlags;Wide wide;
        Node(LodNodeKey key,Node parent){this.key=key;this.parent=parent;children=key.level()==0?LEAF_CHILDREN:new Node[8];}
    }
    public RefinementPlanner(int maxLevel){this.maxLevel=maxLevel;}
    private Node node(LodNodeKey key) {
        Node n=nodes.get(key);if(n!=null)return n;
        Node parent=key.level()==maxLevel?null:node(key.parent());
        n=new Node(key,parent);nodes.put(key,n);
        if(parent==null)roots.add(n);else {parent.children[octant(key)]=n;parent.links++;}
        return n;
    }
    private static int octant(LodNodeKey k){return (k.x()&1)|((k.z()&1)<<1)|((k.y()&1)<<2);}
    public void put(LodNodeKey key,long bytes){
        if(bytes<0)throw new IllegalArgumentException("Negative cost");var n=node(key);if(n.bytes==bytes)return;
        n.bytes=bytes;if(wideRetained.contains(key))retained(n,true);touch(n);
    }
    /** Current-source GPU membership changes incrementally, independently of the last view plan. */
    public void ready(LodNodeKey key,boolean present){
        Node n=nodes.get(key);if(n==null)return;
        if(n.ready==present)return;n.ready=present;
        for(Node parent=n.parent;parent!=null;parent=parent.parent)parent.readyDescendants+=present?1:-1;touch(n);
    }
    public void remove(LodNodeKey key) {
        Node n=nodes.get(key);if(n==null)return;ready(key,false);retained(n,false);n.bytes=-1;touch(n);
        while(n.bytes<0&&n.links==0){nodes.remove(n.key);if(n.parent==null){roots.remove(n);break;}
            Node p=n.parent;p.children[octant(n.key)]=null;p.links--;n=p;}
    }
    public void clear(){nodes.clear();roots.clear();wideRetained=Set.of();wideTargets=null;widePlan=null;}
    private static void touch(Node n){for(;n!=null;n=n.parent)n.change++;}
    /** A predicate changed at this key (or a missing child's source availability changed). */
    public void invalidate(LodNodeKey key){
        for(;;){var n=nodes.get(key);if(n!=null){touch(n);return;}if(key.level()>=maxLevel)return;key=key.parent();}
    }
    private Set<LodNodeKey> wideRetained=Set.of();
    private RefinementSnapshot wideTargets;
    private Plan widePlan;
    private long incrementalPlans,globalPlans,visitedNodes,sourceCompetitionPlans,incrementalSourcePlans,sourceTraversalNodes,sourceResultReuses;
    public long incrementalPlans(){return incrementalPlans;}
    public long globalPlans(){return globalPlans;}
    public long visitedNodes(){return visitedNodes;}
    public long sourceCompetitionPlans(){return sourceCompetitionPlans;}
    public long incrementalSourcePlans(){return incrementalSourcePlans;}
    public long sourceTraversalNodes(){return sourceTraversalNodes;}
    public long sourceResultReuses(){return sourceResultReuses;}
    private static void retained(Node n,boolean present){
        present&=n.bytes>=0;if(n.retained==present)return;n.retained=present;
        for(var p=n.parent;p!=null;p=p.parent)p.retainedDescendants+=present?1:-1;touch(n);
    }
    private void retain(Set<LodNodeKey> next){
        if(next==wideRetained)return;
        java.util.function.BiConsumer<LodNodeKey,Boolean> change=(key,present)->{var n=nodes.get(key);if(n!=null)retained(n,present);};
        if(next instanceof IncrementalSet<LodNodeKey> snapshot)snapshot.changesFrom(wideRetained,change);
        else {
            for(var key:wideRetained)if(!next.contains(key))change.accept(key,false);
            for(var key:next)if(!wideRetained.contains(key))change.accept(key,true);
        }
        wideRetained=next;
    }
    private record Inputs(long epoch,Predicate<LodNodeKey> refine,
                          Predicate<LodNodeKey> requestable,Predicate<LodNodeKey> replaceable,
                          Predicate<LodNodeKey> estimate,Predicate<LodNodeKey> underlay) {}
    /** Owner-confined cache. Only immutable Branch objects escape into a published Plan. */
    private static final class Wide {
        RefinementSnapshot.Branch targets;long bytes,bound,coverage,fallback;
        int complete,deferred,sourceGroups,missing,unavailable,delayedGroups,waitingGroups,childFlags;
        boolean initial,group,delayed,waiting;
    }
    private static final int SEEK=1,GROUP=2,SCAN=4,INCOMPLETE=8,BASE_ESTIMATE=16,CANDIDATE=32;
    private static long add(long a,long b){return b>Long.MAX_VALUE-a?Long.MAX_VALUE:a+b;}
    /**
     * The unopposed frontier is independent of global score order. Its bound charges every admitted node (including
     * intermediate backups) and every known child inspected by a refining group. If that union fits the fresh fill
     * budget, every intermediate step of the ordinary greedy planner fits too. Otherwise use that planner unchanged.
     * Epoch changes invalidate view-wide predicates; local predicate changes must call invalidate(key).
     */
    public Plan planIncremental(long contextEpoch,long fillBudget,long budget,Set<LodNodeKey> retained,
                     ToDoubleFunction<LodNodeKey> priority,Predicate<LodNodeKey> refine,GroupPriority work,
                     Predicate<LodNodeKey> requestable,Predicate<LodNodeKey> replaceable,
                     Predicate<LodNodeKey> estimate,Predicate<LodNodeKey> underlay){
        retain(retained);var inputs=new Inputs(contextEpoch,refine,requestable,replaceable,estimate,underlay);
        var targets=new HashMap<LodNodeKey,RefinementSnapshot.Branch>();
        long bytes=0,bound=0,coverage=0,fallback=0;int complete=0,deferred=0,sourceGroups=0,missing=0,unavailable=0;
        for(var root:roots){
            var value=wide(root,SEEK,inputs);
            if(value.targets!=null)targets.put(root.key,value.targets);
            bytes=add(bytes,value.bytes);bound=add(bound,value.bound);coverage=add(coverage,value.coverage);fallback=add(fallback,value.fallback);
            complete+=value.complete;deferred+=value.deferred;sourceGroups+=value.sourceGroups;missing+=value.missing;unavailable+=value.unavailable;
        }
        if(bound==Long.MAX_VALUE||bound>fillBudget||coverage>budget){
            if(sourceGroups!=0)sourceCompetitionPlans++;
            globalPlans++;return plan(fillBudget,budget,retained,priority,refine,work,requestable,replaceable,estimate,underlay);
        }
        incrementalPlans++;
        wideTargets=RefinementSnapshot.snapshot(wideTargets,targets,maxLevel);
        var status=new Status(sourceGroups,0,missing,unavailable,fallback,bytes-fallback);
        var sources=sourceGroups==0?Sources.EMPTY:sourceOrder(priority,work,requestable);
        if(sourceGroups!=0)incrementalSourcePlans++;
        Set<LodNodeKey> requests=sources.requests,gaps=sources.gaps;
        if(widePlan!=null&&sameOrder(widePlan.sourceRequests(),requests)&&sameOrder(widePlan.sourceGaps(),gaps)){
            requests=widePlan.sourceRequests();gaps=widePlan.sourceGaps();if(sourceGroups!=0)sourceResultReuses++;
        }
        if(widePlan!=null&&widePlan.targets()==wideTargets
                &&widePlan.sourceRequests()==requests&&widePlan.sourceGaps()==gaps&&widePlan.bytes()==bytes&&widePlan.coverageBytes()==coverage&&widePlan.completeGroups()==complete&&widePlan.deferredGroups()==deferred&&widePlan.status().equals(status))return widePlan;
        return widePlan=new Plan(wideTargets,bytes,complete,deferred,requests,coverage,gaps,status);
    }
    private Wide wide(Node n,int flags,Inputs in){
        if(n.wide!=null&&n.wideChange==n.change&&n.wideEpoch==in.epoch&&n.wideFlags==flags)return n.wide;
        visitedNodes++;var previous=n.wide;boolean known=n.bytes>=0,seeking=(flags&SEEK)!=0;
        boolean refining=n.key.level()>0&&in.refine.test(n.key),estimate=known&&in.estimate.test(n.key);
        boolean base=seeking&&known&&(n.retained||(n.retainedDescendants==0&&n.readyDescendants==0)||!refining||in.replaceable.test(n.key)||estimate);
        boolean scan=(flags&SCAN)!=0,baseEstimate=(flags&BASE_ESTIMATE)!=0;
        if(scan&&known&&estimate&&!baseEstimate)scan=false;
        boolean admitted=known&&(base||(flags&GROUP)!=0||scan&&(flags&INCOMPLETE)!=0);
        int missing=0;boolean inspect=known&&n.key.level()>0;
        if(inspect)for(int i=0;i<8;i++)if(n.children[i]==null||n.children[i].bytes<0){
            missing++;
        }
        boolean group=admitted&&refining&&missing==0;
        boolean selected=admitted&&!(group&&!base&&in.replaceable.test(n.key));
        boolean delayed=seeking&&known&&!base&&missing>0,waiting=admitted&&refining&&missing>0;
        long bytes=selected?n.bytes:0,bound=known&&(admitted||(flags&CANDIDATE)!=0)?n.bytes:0,coverage=base?n.bytes:0;
        long fallback=group&&selected?n.bytes:0;int complete=group?1:0,deferred=(delayed?1:0)+(waiting?1:0),sourceGroups=deferred;
        int totalMissing=delayed||waiting?missing:0,unavailable=0;
        if(totalMissing>0)for(var key:n.key.children()){
            var child=nodes.get(key);if((child==null||child.bytes<0)&&!in.requestable.test(key))unavailable++;
        }
        int delayedGroups=delayed?1:0,waitingGroups=waiting?1:0;
        boolean nextScan=base?refining&&in.underlay.test(n.key):scan&&(known?refining&&in.underlay.test(n.key):in.refine.test(n.key));
        boolean nextIncomplete=base||known?missing>0:(flags&INCOMPLETE)!=0;
        boolean nextBaseEstimate=base?estimate:baseEstimate;
        int childFlags=(seeking&&!base?SEEK:0)|(group?GROUP:0)|(nextScan?SCAN:0)|(nextIncomplete?INCOMPLETE:0)
                |(nextBaseEstimate?BASE_ESTIMATE:0)|(admitted&&refining?CANDIDATE:0);
        var previousTargets=previous==null?null:previous.targets;
        var previousChildren=previousTargets==null?null:previousTargets.children;
        var childTargets=previousChildren;
        if(n.key.level()>0&&(childFlags&(SEEK|GROUP|SCAN|CANDIDATE))!=0)for(int i=0;i<8;i++){
            var child=n.children[i];RefinementSnapshot.Branch target=null;
            // CANDIDATE alone charges the immediate child but must not admit or traverse its descendants.
            if(child!=null){
                var value=wide(child,childFlags,in);target=value.targets;
                bytes=add(bytes,value.bytes);bound=add(bound,value.bound);coverage=add(coverage,value.coverage);fallback=add(fallback,value.fallback);
                complete+=value.complete;deferred+=value.deferred;sourceGroups+=value.sourceGroups;totalMissing+=value.missing;unavailable+=value.unavailable;
                delayedGroups+=value.delayedGroups;waitingGroups+=value.waitingGroups;
            }
            // Published arrays are immutable. Copy once, and clear slots even for unvisited/missing children.
            if(target!=(childTargets==null?null:childTargets[i])){
                if(childTargets==previousChildren)childTargets=previousChildren==null?new RefinementSnapshot.Branch[8]:previousChildren.clone();
                childTargets[i]=target;
            }
        }else childTargets=null;
        var targets=RefinementSnapshot.branch(n.key,selected,childTargets,previousTargets);
        var result=previous==null?new Wide():previous;
        result.targets=targets;result.bytes=bytes;result.bound=bound;result.coverage=coverage;result.fallback=fallback;
        result.complete=complete;result.deferred=deferred;result.sourceGroups=sourceGroups;result.missing=totalMissing;result.unavailable=unavailable;
        result.delayedGroups=delayedGroups;result.waitingGroups=waitingGroups;result.childFlags=childFlags;
        result.initial=base||known&&scan&&(flags&INCOMPLETE)!=0;result.group=group;result.delayed=delayed;result.waiting=waiting;
        n.wide=result;n.wideEpoch=in.epoch;n.wideFlags=flags;n.wideChange=n.change;return result;
    }
    private record Sources(Set<LodNodeKey> requests,Set<LodNodeKey> gaps){
        static final Sources EMPTY=new Sources(Set.of(),Set.of());
    }
    private static boolean sameOrder(Set<LodNodeKey> before,Set<LodNodeKey> after){
        if(before==after)return true;if(before.size()!=after.size())return false;
        var a=before.iterator();var b=after.iterator();while(a.hasNext())if(!a.next().equals(b.next()))return false;return true;
    }
    private static boolean sourceRoom(Set<LodNodeKey> requests,Set<LodNodeKey> gaps){return requests.size()<=1016||gaps.size()<=1016;}
    /** Replays the original request order, omitting only nodes that cannot emit or unlock a source request. */
    private Sources sourceOrder(ToDoubleFunction<LodNodeKey> priority,GroupPriority work,Predicate<LodNodeKey> requestable){
        var requests=new LinkedHashSet<LodNodeKey>();var gaps=new LinkedHashSet<LodNodeKey>();
        // coarse() records delayed ancestors in root/child preorder before it starts the expansion queue.
        for(var root:roots){delayedSources(root,requests,gaps,requestable);if(!sourceRoom(requests,gaps))break;}
        if(sourceRoom(requests,gaps)){
            Comparator<Node> order=Comparator.comparingDouble((Node n)->n.rank)
                    .thenComparing(Comparator.comparingInt((Node n)->n.key.level()).reversed())
                    .thenComparingInt(n->n.key.x()).thenComparingInt(n->n.key.y()).thenComparingInt(n->n.key.z());
            var pending=new PriorityQueue<Node>(Comparator.comparingDouble((Node n)->n.workRank).thenComparing(order));
            var queued=Collections.newSetFromMap(new IdentityHashMap<Node,Boolean>());
            for(var root:roots)initialSources(root,pending,queued,priority,work);
            while(!pending.isEmpty()&&sourceRoom(requests,gaps)){
                var n=pending.remove();sourceTraversalNodes++;var value=n.wide;
                if(value.waiting)requestMissing(n,requests,gaps,requestable);
                // Already-initial partial nodes must not be enqueued a second time when a complete ancestor expands.
                if(value.group)for(var child:n.children)if(child!=null&&child.wide.waitingGroups>0&&queued.add(child)){
                    rank(child,priority,work);pending.add(child);
                }
            }
        }
        return new Sources(Collections.unmodifiableSet(requests),Collections.unmodifiableSet(gaps));
    }
    private void delayedSources(Node n,Set<LodNodeKey> requests,Set<LodNodeKey> gaps,Predicate<LodNodeKey> requestable){
        var value=n.wide;if(value.delayedGroups==0||!sourceRoom(requests,gaps))return;sourceTraversalNodes++;
        if(value.delayed)requestMissing(n,requests,gaps,requestable);
        if((value.childFlags&SEEK)!=0)for(var child:n.children)if(child!=null)delayedSources(child,requests,gaps,requestable);
    }
    private void initialSources(Node n,PriorityQueue<Node> pending,Set<Node> queued,ToDoubleFunction<LodNodeKey> priority,GroupPriority work){
        var value=n.wide;if(value.waitingGroups==0)return;sourceTraversalNodes++;
        if(value.initial&&queued.add(n)){rank(n,priority,work);pending.add(n);}
        if((value.childFlags&(SEEK|GROUP|SCAN|CANDIDATE))!=0)for(var child:n.children)if(child!=null)initialSources(child,pending,queued,priority,work);
    }
    public Plan plan(long budget,ToDoubleFunction<LodNodeKey> priority,Predicate<LodNodeKey> refine) {
        return plan(budget,budget,Set.of(),priority,refine);
    }
    public Plan plan(long fillBudget,long budget,Set<LodNodeKey> retained,ToDoubleFunction<LodNodeKey> priority,Predicate<LodNodeKey> refine) {
        return plan(fillBudget,budget,retained,priority,refine,null);
    }
    public Plan plan(long fillBudget,long budget,Set<LodNodeKey> retained,ToDoubleFunction<LodNodeKey> priority,
                     Predicate<LodNodeKey> refine,GroupPriority work) {
        return plan(fillBudget,budget,retained,priority,refine,work,key->true);
    }
    public Plan plan(long fillBudget,long budget,Set<LodNodeKey> retained,ToDoubleFunction<LodNodeKey> priority,
                     Predicate<LodNodeKey> refine,GroupPriority work,Predicate<LodNodeKey> requestable) {
        return plan(fillBudget,budget,retained,priority,refine,work,requestable,key->false);
    }
    public Plan plan(long fillBudget,long budget,Set<LodNodeKey> retained,ToDoubleFunction<LodNodeKey> priority,
                     Predicate<LodNodeKey> refine,GroupPriority work,Predicate<LodNodeKey> requestable,Predicate<LodNodeKey> replaceable) {
        return plan(fillBudget,budget,retained,priority,refine,work,requestable,replaceable,key->false);
    }
    /**
     * Replacement credit requires a current complete GPU subtree, and never removes base coverage. An estimate is base
     * coverage until its subtree can replace it, even when some finer nodes below it are already drawn: deferring it
     * kept only those few and left the rest of its area blank until every sibling existed.
     */
    public Plan plan(long fillBudget,long budget,Set<LodNodeKey> retained,ToDoubleFunction<LodNodeKey> priority,
                     Predicate<LodNodeKey> refine,GroupPriority work,Predicate<LodNodeKey> requestable,Predicate<LodNodeKey> replaceable,
                     Predicate<LodNodeKey> estimate) {
        return plan(fillBudget,budget,retained,priority,refine,work,requestable,replaceable,estimate,key->false);
    }
    /**
     * underlay: estimates whose real descendants are admitted beneath them while their subtree is incomplete. The
     * renderer masks such an estimate wherever those descendants draw, so real terrain need not wait for every octant.
     */
    public Plan plan(long fillBudget,long budget,Set<LodNodeKey> retained,ToDoubleFunction<LodNodeKey> priority,
                     Predicate<LodNodeKey> refine,GroupPriority work,Predicate<LodNodeKey> requestable,Predicate<LodNodeKey> replaceable,
                     Predicate<LodNodeKey> estimate,Predicate<LodNodeKey> underlay) {
        Comparator<Node> order=Comparator.comparingDouble((Node n)->n.rank)
                .thenComparing(Comparator.comparingInt((Node n)->n.key.level()).reversed())
                .thenComparingInt(n->n.key.x()).thenComparingInt(n->n.key.y()).thenComparingInt(n->n.key.z());
        // A newly received coarse ancestor can cover a larger, still sparse
        // volume. Adopting it immediately would retire already useful children
        // and then wait forever for unrelated missing octants. Keep the previous
        // finer bases until a current GPU subtree can safely cover the ancestor.
        // New sibling bases may still fill previously uncovered space meanwhile.
        var heldAncestors=new HashSet<Node>();
        for(var key:retained){
            Node n=nodes.get(key);if(n==null||n.bytes<0)continue;
            while(n.parent!=null){n=n.parent;if(!heldAncestors.add(n))break;}
        }
        var base=new ArrayList<Node>();var delayed=new ArrayList<Node>();
        for(Node root:roots)coarse(root,base,delayed,retained,heldAncestors,refine,replaceable,estimate);
        long heldCoverageBytes=0;for(Node n:base)heldCoverageBytes=Math.addExact(heldCoverageBytes,n.bytes);
        // Actual pressure is allowed to coarsen; retaining detail must never
        // turn a budget reduction into loss of required coverage.
        if(heldCoverageBytes>budget){base.clear();delayed.clear();for(Node root:roots)coarse(root,base);}
        var protectedRoots=Set.copyOf(base);
        for(Node n:base)rank(n,priority,work);
        base.sort(order);
        var selected=new HashSet<LodNodeKey>();
        var pending=new PriorityQueue<Node>(Comparator.comparingDouble((Node n)->n.workRank).thenComparing(order));
        var requests=new LinkedHashSet<LodNodeKey>();
        var gaps=new LinkedHashSet<LodNodeKey>();
        long bytes=0,coverageBytes=0,fallbackBytes=0;int complete=0,deferred=0,sourceGroups=0,budgetGroups=0,missingChildren=0,unavailableChildren=0;
        for(Node parent:delayed){
            int missing=0,unavailable=0;
            for(var key:parent.key.children()){
                Node child=nodes.get(key);if(child!=null&&child.bytes>=0)continue;
                missing++;if(!requestable.test(key))unavailable++;
            }
            if(missing>0){sourceGroups++;deferred++;missingChildren+=missing;unavailableChildren+=unavailable;
                requestMissing(parent,requests,gaps,requestable);}
        }
        for(Node n:base)coverageBytes=Math.addExact(coverageBytes,n.bytes);
        // Growth reserve applies to optional refinements. Required coverage may use
        // the full budget, otherwise a smaller child group can displace an untouched base node.
        for(Node n:base)if(n.bytes<=budget-bytes){selected.add(n.key);bytes+=n.bytes;pending.add(n);}else {deferred++;budgetGroups++;}
        // Admit available descendants while retaining base coverage. Progressive
        // demand must continue through present intermediates too: their incomplete
        // children still contain useful finer geometry.
        var below=new ArrayDeque<Node>();var descendants=new ArrayDeque<Node>();var partial=new ArrayList<Node>();
        for(Node n:base)if(selected.contains(n.key)&&underlay.test(n.key)&&refine.test(n.key)){
            below.push(n);
            while(!below.isEmpty()){
                Node parent=below.pop();boolean incomplete=hasMissingGeometry(parent);
                for(Node child:parent.children)if(child!=null)descendants.push(child);
                while(!descendants.isEmpty()){
                    Node child=descendants.pop();
                    if(child.bytes<0){if(refine.test(child.key))for(Node next:child.children)if(next!=null)descendants.push(next);continue;}
                    if(estimate.test(child.key)&&!estimate.test(n.key)||selected.contains(child.key))continue;
                    // Complete groups keep their growth-reserve admission rule.
                    // Only incomplete groups need individual descendant admission.
                    if(incomplete){rank(child,priority,work);partial.add(child);}
                    if(child.key.level()>0&&underlay.test(child.key)&&refine.test(child.key))below.push(child);
                }
            }
        }
        // Budget competition is global, independent of base/hash membership and child traversal order.
        partial.sort(Comparator.comparingDouble((Node n)->n.workRank).thenComparing(order));
        for(var child:partial){
            if(selected.contains(child.key))continue;
            if(child.bytes>fillBudget-bytes){deferred++;budgetGroups++;continue;}
            selected.add(child.key);bytes+=child.bytes;pending.add(child);
        }
        while(coverageBytes<=budget&&!pending.isEmpty()) {
            Node parent=pending.remove();if(parent.key.level()==0||!refine.test(parent.key))continue;
            long cost=0;boolean ready=true,existing=true,fits=true;
            int missing=0,unavailable=0;
            for(int i=0;i<8;i++){Node child=parent.children[i];if(child==null||child.bytes<0){
                    ready=false;existing=false;missing++;
                    var key=child==null?new LodNodeKey(parent.key.level()-1,parent.key.x()*2+(i&1),parent.key.y()*2+((i>>2)&1),parent.key.z()*2+((i>>1)&1)):child.key;
                    if(!requestable.test(key))unavailable++;
                    continue;}
                existing&=child.ready||retained.contains(child.key)||replaceable.test(child.key);
                if(child.bytes>budget-cost)fits=false;else if(!selected.contains(child.key))cost+=child.bytes;}
            if(!ready){sourceGroups++;missingChildren+=missing;unavailableChildren+=unavailable;}
            boolean replace=ready&&!protectedRoots.contains(parent)&&replaceable.test(parent.key);
            long extra=cost-(replace?parent.bytes:0);
            if(!fits||extra>(existing?budget:fillBudget)-bytes){deferred++;budgetGroups++;continue;}
            if(!ready){
                deferred++;
                // Sparse startup metadata is only a preload hint. Screen demand can
                // discover children that never had a GPU node-table slot.
                requestMissing(parent,requests,gaps,requestable);
                continue;
            }
            // Base coverage survives edits and pressure. Intermediate backups can
            // leave only after a complete current GPU subtree already exists.
            bytes+=extra;if(replace)selected.remove(parent.key);else fallbackBytes+=parent.bytes;complete++;
            for(Node child:parent.children){rank(child,priority,work);if(selected.add(child.key))pending.add(child);}
        }
        return new Plan(Set.copyOf(selected),bytes,complete,deferred,Collections.unmodifiableSet(requests),coverageBytes,Collections.unmodifiableSet(gaps),
                new Status(sourceGroups,budgetGroups,missingChildren,unavailableChildren,fallbackBytes,bytes-fallbackBytes));
    }
    private static boolean hasMissingGeometry(Node node){
        for(var child:node.children)if(child==null||child.bytes<0)return true;
        return false;
    }
    private static void rank(Node n,ToDoubleFunction<LodNodeKey> priority,GroupPriority work){
        n.rank=priority.applyAsDouble(n.key);
        if(work==null||n.key.level()==0){n.workRank=n.rank;return;}
        long cost=0;
        // Unknown geometry carries an estimate, never an invented admission cost.
        // Actual admission below still requires all eight exact child costs.
        for(Node child:n.children){long bytes=child==null||child.bytes<0?Math.max(65536,n.bytes):child.bytes;
            cost=bytes>Long.MAX_VALUE-cost?Long.MAX_VALUE:cost+bytes;}
        n.workRank=work.rank(n.key,cost);
    }
    private static void coarse(Node n,List<Node> out){
        if(n.bytes>=0){out.add(n);return;}for(Node child:n.children)if(child!=null)coarse(child,out);
    }
    private static void coarse(Node n,List<Node> out,List<Node> delayed,Set<LodNodeKey> retained,
                               Set<Node> heldAncestors,Predicate<LodNodeKey> refine,Predicate<LodNodeKey> readySubtree,Predicate<LodNodeKey> estimate){
        if(n.bytes>=0){
            if(retained.contains(n.key)||(!heldAncestors.contains(n)&&n.readyDescendants==0)||!refine.test(n.key)||readySubtree.test(n.key)
                    ||estimate.test(n.key)){out.add(n);return;}
            delayed.add(n);
        }
        for(Node child:n.children)if(child!=null)coarse(child,out,delayed,retained,heldAncestors,refine,readySubtree,estimate);
    }
    private void requestMissing(Node parent,Set<LodNodeKey> requests,Set<LodNodeKey> gaps,Predicate<LodNodeKey> requestable){
        boolean room=requests.size()<=1024-8,gapRoom=gaps.size()<=1024-8;
        if(room||gapRoom)for(var key:parent.key.children()){
            Node child=nodes.get(key);if(child!=null&&child.bytes>=0)continue;
            if(gapRoom)gaps.add(key);
            if(room&&requestable.test(key))requests.add(key);
        }
    }
}
