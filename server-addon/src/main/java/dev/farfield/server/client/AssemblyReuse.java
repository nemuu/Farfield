package dev.farfield.server.client;

import java.util.HashMap;
import java.util.Map;
import java.util.function.LongPredicate;

/** Client-owner history. Raw cache hits alone never create completion proof. */
final class AssemblyReuse {
    record Proof(long version,String content,long epoch,boolean exact){
        Proof(long version,String content,long epoch){this(version,content,epoch,true);}
        boolean matches(Proof next){
            return epoch>0&&epoch==next.epoch&&(version==next.version||exact&&version<next.version)&&content.equals(next.content);
        }
        Proof withExact(boolean value){return new Proof(version,content,epoch,value);}
    }
    private final Map<Long,Proof> completed=new HashMap<>();
    Proof completed(long key){return completed.get(key);}
    // Invalidate BEFORE any new batch can write: A -> partial B -> A must rebuild all of A.
    void started(long key){completed.remove(key);}
    void completed(long key,Proof proof){if(proof.epoch>0)completed.put(key,proof);}
    void removeIf(LongPredicate predicate){completed.keySet().removeIf(predicate::test);}
}
