package dev.farfield.server.generation;

import java.util.NoSuchElementException;

/** A square of real chunk columns, represented without materializing its coordinates. */
public record GenerationArea(int x, int z, int radius) {
    public static final int MAX_RADIUS = 2048;
    public static final int MIN_CHUNK = -1_874_999, MAX_CHUNK = 1_874_998;

    public GenerationArea {
        if (radius < 0 || radius > MAX_RADIUS) throw new IllegalArgumentException("Invalid generation radius (expected 0..2048)");
        if ((long) x - radius < MIN_CHUNK || (long) x + radius > MAX_CHUNK
                || (long) z - radius < MIN_CHUNK || (long) z + radius > MAX_CHUNK)
            throw new IllegalArgumentException("Area crosses the supported world coordinates");
    }

    public int minX() { return x - radius; }
    public int maxX() { return x + radius; }
    public int minZ() { return z - radius; }
    public int maxZ() { return z + radius; }
    public long columns() { long diameter = 2L * radius + 1; return diameter * diameter; }
    public Cursor cursor() { return new Cursor(this); }
    public Cursor cursor(long emitted) {
        if(emitted<0||emitted>columns())throw new IllegalArgumentException("Cursor outside area");
        var result=new Cursor(this);result.emitted=emitted;return result;
    }
    public record Position(int x, int z) {}

    /** Constant-space square spiral, visiting each ring after the inner ring is complete. */
    public static final class Cursor {
        private final GenerationArea area;
        private long emitted;

        private Cursor(GenerationArea area) { this.area = area; }
        public boolean hasNext() { return emitted < area.columns(); }
        public long remaining() { return area.columns() - emitted; }
        public long emitted() { return emitted; }
        public Position peek() {
            if (!hasNext()) throw new NoSuchElementException();
            if(emitted==0)return new Position(area.x,area.z);
            int ring=(int)Math.ceil((Math.sqrt(emitted+1)-1)/2);
            long side=2L*ring,offset=emitted-(side-1)*(side-1);int x,z;
            if(offset<side){x=ring;z=1-ring+(int)offset;}
            else if(offset<side*2){x=ring-1-(int)(offset-side);z=ring;}
            else if(offset<side*3){x=-ring;z=ring-1-(int)(offset-side*2);}
            else {x=1-ring+(int)(offset-side*3);z=-ring;}
            return new Position(area.x+x,area.z+z);
        }
        public void advance() {
            if (!hasNext()) throw new NoSuchElementException();
            emitted++;
        }
        public long skipRemaining() {
            long skipped = remaining(); emitted = area.columns(); return skipped;
        }
    }
}
