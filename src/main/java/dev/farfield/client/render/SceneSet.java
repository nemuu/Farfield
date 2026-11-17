package dev.farfield.client.render;

import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Persistent membership trie. Single keys live inline; only true hash collisions need arrays. */
final class SceneSet<K> extends AbstractSet<K> {
    private sealed interface Node permits Leaf,Branch {}
    private sealed interface Leaf extends Node permits Single,Collision {
        int hash(); int count(); Object key(int i);
    }
    private record Single(int hash,Object key) implements Leaf {
        public int count(){return 1;}
        public Object key(int i){return key;}
    }
    private record Collision(int hash,Object[] keys) implements Leaf {
        public int count(){return keys.length;}
        public Object key(int i){return keys[i];}
    }
    private record Branch(int bitmap,Node[] children) implements Node {}
    private final Node root;
    private final int size;
    private SceneSet(Node root,int size){this.root=root;this.size=size;}
    static <K> SceneSet<K> empty(){return new SceneSet<>(null,0);}
    static <K> SceneSet<K> copyOf(Set<K> keys){
        if(keys instanceof SceneSet<K> scene)return scene;
        SceneSet<K> result=empty();for(K key:keys)result=result.with(key);return result;
    }
    private static int hash(Object key){int h=key.hashCode();return h^(h>>>16);}
    @Override public int size(){return size;}
    @Override public boolean contains(Object key){
        if(key==null)return false;
        int hash=hash(key),shift=0;Node node=root;
        while(node instanceof Branch b){
            int bit=1<<((hash>>>shift)&31);if((b.bitmap&bit)==0)return false;
            node=b.children[Integer.bitCount(b.bitmap&(bit-1))];shift+=5;
        }
        if(node instanceof Leaf l&&l.hash()==hash)for(int i=0;i<l.count();i++){Object loc=l.key(i);if(key==loc||key.equals(loc))return true;}
        return false;
    }
    SceneSet<K> with(K key){
        Objects.requireNonNull(key);return contains(key)?this:new SceneSet<>(put(root,hash(key),key,0),size+1);
    }
    SceneSet<K> without(K key){return !contains(key)?this:new SceneSet<>(remove(root,hash(key),key,0),size-1);}
    private static Node put(Node node,int hash,Object key,int shift){
        if(node==null)return new Single(hash,key);
        if(node instanceof Leaf l){
            if(l.hash()==hash){Object[] keys=new Object[l.count()+1];for(int i=0;i<l.count();i++)keys[i]=l.key(i);keys[l.count()]=key;return new Collision(hash,keys);}
            int a=(l.hash()>>>shift)&31,b=(hash>>>shift)&31;
            if(a==b)return new Branch(1<<a,new Node[]{put(l,hash,key,shift+5)});
            Node next=new Single(hash,key);return new Branch((1<<a)|(1<<b),a<b?new Node[]{l,next}:new Node[]{next,l});
        }
        Branch b=(Branch)node;int bit=1<<((hash>>>shift)&31),index=Integer.bitCount(b.bitmap&(bit-1));
        if((b.bitmap&bit)!=0){Node[] children=b.children.clone();children[index]=put(children[index],hash,key,shift+5);return new Branch(b.bitmap,children);}
        Node[] children=new Node[b.children.length+1];System.arraycopy(b.children,0,children,0,index);
        System.arraycopy(b.children,index,children,index+1,b.children.length-index);children[index]=new Single(hash,key);return new Branch(b.bitmap|bit,children);
    }
    private static Node remove(Node node,int hash,Object key,int shift){
        if(node instanceof Leaf l){
            if(l.count()==1)return null;
            if(l.count()==2)return new Single(hash,l.key(key.equals(l.key(0))?1:0));
            Object[] keys=new Object[l.count()-1];int out=0;for(int i=0;i<l.count();i++)if(!key.equals(l.key(i)))keys[out++]=l.key(i);return new Collision(hash,keys);
        }
        Branch b=(Branch)node;int bit=1<<((hash>>>shift)&31),index=Integer.bitCount(b.bitmap&(bit-1));
        Node next=remove(b.children[index],hash,key,shift+5);
        if(next!=null){Node[] children=b.children.clone();children[index]=next;return new Branch(b.bitmap,children);}
        if(b.children.length==1)return null;
        Node[] children=new Node[b.children.length-1];System.arraycopy(b.children,0,children,0,index);
        System.arraycopy(b.children,index+1,children,index,children.length-index);
        return children.length==1&&children[0] instanceof Leaf?children[0]:new Branch(b.bitmap^bit,children);
    }
    void changesFrom(SceneSet<K> previous,BiConsumer<K,Boolean> changed){diff(root,previous.root,previous,changed);}
    @FunctionalInterface interface Step<K> { boolean accept(K key,boolean present); }
    /** At most {@code limit} membership changes from this set toward {@code target}; {@code target} itself once within reach. */
    SceneSet<K> stepToward(SceneSet<K> target,int limit){
        if(target==this)return this;
        var step=new Object(){SceneSet<K> next=SceneSet.this;int left=limit;};
        boolean complete=diffLimited(target.root,root,target,this,(key,present)->{
            step.next=present?step.next.with(key):step.next.without(key);return --step.left>0;});
        return complete?target:step.next;
    }
    /** {@link #diff} that stops when {@code changed} returns false; true when every difference was visited. */
    private static <K> boolean diffLimited(Node now,Node old,SceneSet<K> current,SceneSet<K> previous,Step<K> changed){
        if(now==old)return true;
        if(now instanceof Branch a&&old instanceof Branch b){
            int bits=a.bitmap|b.bitmap;
            while(bits!=0){int bit=Integer.lowestOneBit(bits);bits^=bit;
                if(!diffLimited((a.bitmap&bit)==0?null:a.children[Integer.bitCount(a.bitmap&(bit-1))],
                        (b.bitmap&bit)==0?null:b.children[Integer.bitCount(b.bitmap&(bit-1))],current,previous,changed))return false;}
            return true;
        }
        if(!SceneSet.<K>walkLimited(old,k->current.contains(k)||changed.accept(k,false)))return false;
        return SceneSet.<K>walkLimited(now,k->previous.contains(k)||changed.accept(k,true));
    }
    @SuppressWarnings("unchecked") private static <K> boolean walkLimited(Node node,java.util.function.Predicate<K> action){
        if(node==null)return true;
        if(node instanceof Leaf l){for(int i=0;i<l.count();i++)if(!action.test((K)l.key(i)))return false;return true;}
        Branch b=(Branch)node;
        for(Node child:b.children)if(!walkLimited(child,action))return false;
        return true;
    }
    private void diff(Node now,Node old,SceneSet<K> previous,BiConsumer<K,Boolean> changed){
        if(now==old)return;
        if(now instanceof Branch a&&old instanceof Branch b){
            int bits=a.bitmap|b.bitmap;
            while(bits!=0){int bit=Integer.lowestOneBit(bits);bits^=bit;
                diff((a.bitmap&bit)==0?null:a.children[Integer.bitCount(a.bitmap&(bit-1))],
                     (b.bitmap&bit)==0?null:b.children[Integer.bitCount(b.bitmap&(bit-1))],previous,changed);}
            return;
        }
        walk(old,k->{if(!contains(k))changed.accept(k,false);});
        walk(now,k->{if(!previous.contains(k))changed.accept(k,true);});
    }
    @SuppressWarnings("unchecked") private void walk(Node node,Consumer<? super K> action){
        if(node instanceof Leaf l){for(int i=0;i<l.count();i++)action.accept((K)l.key(i));}
        else if(node instanceof Branch b)for(Node child:b.children)walk(child,action);
    }
    @Override public void forEach(Consumer<? super K> action){Objects.requireNonNull(action);walk(root,action);}
    @Override public Iterator<K> iterator(){
        return new Iterator<>(){
            final ArrayDeque<Node> stack=new ArrayDeque<>();Leaf leaf;int offset;
            {if(root!=null)stack.push(root);advance();}
            private void advance(){
                while((leaf==null||offset==leaf.count())&&!stack.isEmpty()){
                    Node n=stack.pop();if(n instanceof Leaf l){leaf=l;offset=0;}
                    else{Node[] children=((Branch)n).children;for(int i=children.length-1;i>=0;i--)stack.push(children[i]);}
                }
            }
            public boolean hasNext(){return leaf!=null&&offset<leaf.count();}
            @SuppressWarnings("unchecked") public K next(){if(!hasNext())throw new NoSuchElementException();K key=(K)leaf.key(offset++);advance();return key;}
        };
    }
}
