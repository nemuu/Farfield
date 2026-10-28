package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;
import java.util.function.BiConsumer;

/** Immutable spatial set: changing one branch does not copy or walk the other branches. */
final class RefinementSnapshot extends AbstractSet<LodNodeKey> implements IncrementalSet<LodNodeKey> {
    static final class Branch {
        final LodNodeKey key;
        final boolean selected;
        final Branch[] children;
        final int size,hash;
        Branch(LodNodeKey key,boolean selected,Branch[] children){
            this.key=key;this.selected=selected;this.children=children;
            int size=selected?1:0,hash=selected?key.hashCode():0;
            if(children!=null)for(var child:children)if(child!=null){
                size+=child.size;hash+=child.hash;
            }
            this.size=size;this.hash=hash;
        }
    }
    static Branch branch(LodNodeKey key,boolean selected,Branch[] children,Branch previous){
        // Factory results are nonempty and their arrays immutable. A borrowed array needs no rescan.
        if(previous!=null&&previous.selected==selected&&previous.children==children)return previous;
        boolean any=selected;if(!any&&children!=null)for(var child:children)if(child!=null){any=true;break;}
        if(!any)return null;
        if(previous!=null&&previous.selected==selected&&Arrays.equals(previous.children,children))return previous;
        return new Branch(key,selected,children);
    }
    private final Map<LodNodeKey,Branch> roots;
    private final int level,size,hash;
    RefinementSnapshot(Map<LodNodeKey,Branch> roots,int level){
        this.roots=Map.copyOf(roots);this.level=level;int size=0,hash=0;
        for(var branch:roots.values()){size+=branch.size;hash+=branch.hash;}this.size=size;this.hash=hash;
    }
    static RefinementSnapshot snapshot(RefinementSnapshot previous,Map<LodNodeKey,Branch> roots,int level){
        return previous!=null&&previous.roots.equals(roots)?previous:new RefinementSnapshot(roots,level);
    }
    @Override public int size(){return size;}
    @Override public int hashCode(){return hash;}
    @Override public boolean contains(Object value){
        if(!(value instanceof LodNodeKey key)||key.level()>level)return false;
        int shift=level-key.level();var branch=roots.get(new LodNodeKey(level,key.x()>>shift,key.y()>>shift,key.z()>>shift));
        for(int current=level;branch!=null;current--){
            if(current==key.level())return branch.selected;
            int bits=current-key.level()-1,index=((key.x()>>bits)&1)|(((key.z()>>bits)&1)<<1)|(((key.y()>>bits)&1)<<2);
            branch=branch.children==null?null:branch.children[index];
        }
        return false;
    }
    @Override public Iterator<LodNodeKey> iterator(){
        return new Iterator<>(){
            final ArrayDeque<Branch> pending=new ArrayDeque<>(roots.values());LodNodeKey next;
            {advance();}
            private void advance(){next=null;while(!pending.isEmpty()){
                var branch=pending.pop();if(branch.children!=null)for(int i=7;i>=0;i--)if(branch.children[i]!=null)pending.push(branch.children[i]);
                if(branch.selected){next=branch.key;return;}
            }}
            public boolean hasNext(){return next!=null;}
            public LodNodeKey next(){if(next==null)throw new NoSuchElementException();var result=next;advance();return result;}
        };
    }
    @Override public void changesFrom(Set<LodNodeKey> previous,BiConsumer<LodNodeKey,Boolean> change){
        if(previous==this)return;
        if(previous instanceof RefinementSnapshot before&&before.level==level){
            var keys=new HashSet<>(roots.keySet());keys.addAll(before.roots.keySet());
            for(var key:keys)changes(before.roots.get(key),roots.get(key),change);
        }else{
            for(var key:previous)if(!contains(key))change.accept(key,false);
            for(var key:this)if(!previous.contains(key))change.accept(key,true);
        }
    }
    private static void changes(Branch before,Branch after,BiConsumer<LodNodeKey,Boolean> change){
        if(before==after)return;
        boolean old=before!=null&&before.selected,now=after!=null&&after.selected;
        if(old!=now)change.accept(now?after.key:before.key,now);
        for(int i=0;i<8;i++){
            var a=before==null||before.children==null?null:before.children[i];var b=after==null||after.children==null?null:after.children[i];
            if(a!=null||b!=null)changes(a,b,change);
        }
    }
}
