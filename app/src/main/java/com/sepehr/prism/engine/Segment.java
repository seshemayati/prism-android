package com.sepehr.prism.engine;

/** One byte range [start, end). {@code pos} is the next byte to fetch;
 *  {@code end} may shrink when another worker steals the tail (work stealing,
 *  exactly like upstream prism-engine dynamic segmentation). */
public final class Segment {
    public final long start;
    public volatile long pos;
    public volatile long end;

    public Segment(long start, long pos, long end) {
        this.start = start; this.pos = pos; this.end = end;
    }
    public long remaining() { return Math.max(0, end - pos); }
    public long downloaded() { return Math.max(0, pos - start); }
    public boolean done() { return pos >= end; }
    public String serialize() { return start + ":" + pos + ":" + end; }
    public static Segment parse(String s) {
        String[] p = s.split(":");
        return new Segment(Long.parseLong(p[0]), Long.parseLong(p[1]), Long.parseLong(p[2]));
    }
}
