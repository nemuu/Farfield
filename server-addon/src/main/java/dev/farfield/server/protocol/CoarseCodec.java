package dev.farfield.server.protocol;

import java.io.*;
import java.util.zip.*;

/** Separate schema in the bounded encoded-terrain envelope used by ColumnFiles. No client resources or numeric registry IDs. */
public final class CoarseCodec {
    public static final int SCHEMA=1;
    private CoarseCodec(){}
    public static ColumnCodec.Encoded encode(CoarseColumn column)throws IOException{
        var grid=ColumnCodec.encode(column.grid());var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(bytes)){
            out.writeInt(0x46464348);out.writeInt(SCHEMA);out.writeInt(column.level());out.writeInt(column.x());out.writeInt(column.z());
            out.writeInt(column.worldMinY());out.writeInt(column.worldHeight());out.writeBoolean(column.sky());
            out.writeUTF(grid.hash());out.writeInt(grid.rawBytes());out.writeInt(grid.wireBytes());out.write(grid.compressed());
        }
        byte[] raw=bytes.toByteArray();return new ColumnCodec.Encoded(ColumnCodec.hash(raw),raw.length,raw);
    }
    public static CoarseColumn decode(ColumnCodec.Encoded data)throws IOException{
        byte[] raw=data.compressed();if(raw.length!=data.rawBytes()||!ColumnCodec.hash(raw).equals(data.hash()))throw new IOException("Coarse hash/size mismatch");
        try(var in=new DataInputStream(new ByteArrayInputStream(raw))){
            if(in.readInt()!=0x46464348||in.readInt()!=SCHEMA)throw new IOException("Unsupported coarse schema");
            int level=in.readInt(),x=in.readInt(),z=in.readInt(),min=in.readInt(),height=in.readInt();boolean sky=in.readBoolean();
            String hash=in.readUTF();int bytes=in.readInt(),wire=in.readInt();
            if(wire<1||wire>ColumnCodec.MAX_BYTES||wire!=in.available())throw new IOException("Invalid coarse payload length");
            var grid=ColumnCodec.decode(new ColumnCodec.Encoded(hash,bytes,in.readNBytes(wire)));
            return new CoarseColumn(level,x,z,min,height,sky,grid);
        }catch(IllegalArgumentException bad){throw new IOException("Invalid coarse column",bad);}
    }
}
