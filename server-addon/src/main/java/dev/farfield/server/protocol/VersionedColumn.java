package dev.farfield.server.protocol;

public record VersionedColumn(long revision, ColumnCodec.Encoded data) {
    public static final long MAX_REVISION=Long.MAX_VALUE/16;
    public VersionedColumn { if(revision<1||revision>MAX_REVISION)throw new IllegalArgumentException("Invalid revision"); }
}
