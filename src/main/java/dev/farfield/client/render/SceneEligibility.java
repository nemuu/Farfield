package dev.farfield.client.render;

import java.util.BitSet;
import java.util.List;
import java.util.function.Predicate;

/** Tracks exceptional slots; a local geometry change does not recheck the entire scene. */
final class SceneEligibility<T> {
    private List<T> previous=List.of();
    private final BitSet rejected=new BitSet();
    boolean update(List<T> next,Predicate<T> eligible){
        if(next==previous)return rejected.isEmpty();
        if(next instanceof SceneList<T> scene)scene.changesFrom(previous,index->{
            T value=index<next.size()?next.get(index):null;
            rejected.set(index,value!=null&&!eligible.test(value));
        });
        else {
            rejected.clear();
            for(int i=0;i<next.size();i++){T value=next.get(i);if(value!=null&&!eligible.test(value))rejected.set(i);}
        }
        previous=next;return rejected.isEmpty();
    }
}
