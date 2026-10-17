package dev.farfield.server.storage;

import dev.farfield.server.protocol.*;
import java.io.*;

/** Cache-only envelope. Dependency stamps are never part of the terrain wire protocol. */
public record StampedColumn(String stamp,VersionedColumn column) {
    public VersionedColumn encode()throws IOException{
        var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(bytes)){
            out.writeInt(0x46465331);out.writeUTF(stamp);out.writeUTF(column.data().hash());
            out.writeInt(column.data().rawBytes());out.writeInt(column.data().wireBytes());out.write(column.data().compressed());
        }
        byte[] value=bytes.toByteArray();
        if(value.length>ColumnCodec.MAX_BYTES)throw new IOException("Stamped terrain exceeds cache bounds");
        return new VersionedColumn(column.revision(),new ColumnCodec.Encoded(ColumnCodec.hash(value),value.length,value));
    }
    public static StampedColumn decode(VersionedColumn stored)throws IOException{
        byte[] bytes=stored.data().compressed();
        if(!ColumnCodec.hash(bytes).equals(stored.data().hash()))throw new IOException("Corrupt stamped terrain");
        try(var in=new DataInputStream(new ByteArrayInputStream(bytes))){
            if(in.readInt()!=0x46465331)throw new IOException("Unknown stamped terrain schema");
            String stamp=in.readUTF(),hash=in.readUTF();int raw=in.readInt(),size=in.readInt();
            if(!stamp.matches("[0-9a-f]{64}")||size<1||size>ColumnCodec.MAX_BYTES)throw new IOException("Invalid stamped terrain");
            byte[] data=in.readNBytes(size);if(data.length!=size||in.read()!=-1)throw new IOException("Truncated stamped terrain");
            return new StampedColumn(stamp,new VersionedColumn(stored.revision(),new ColumnCodec.Encoded(hash,raw,data)));
        }catch(IllegalArgumentException bad){throw new IOException("Invalid stamped terrain",bad);}
    }
}
