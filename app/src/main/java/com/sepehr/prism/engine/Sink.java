package com.sepehr.prism.engine;

import java.io.IOException;

/** Positioned-write target. Data goes straight to its final offset, no merge
 *  step (upstream design). Implementations: RandomAccessFile (tests),
 *  FileChannel over a ParcelFileDescriptor (MediaStore / SAF on Android). */
public interface Sink {
    void writeAt(long offset, byte[] buf, int off, int len) throws IOException;
    void setLength(long length) throws IOException;
    long length() throws IOException;
    void sync() throws IOException;
    void close() throws IOException;
}
