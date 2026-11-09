package com.vladimir.spatiallinux;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.FileDescriptor;

/**
 * Headset microphone -> Linux. PulseAudio's headset_mic source reads raw PCM
 * (48 kHz mono s16le) from a FIFO in the rootfs; this records the Android mic into it.
 * LinuxService switches it on only while a Linux app is capturing, so the rest of the
 * time the mic is released, like any other app that stopped recording.
 */
final class MicBridge {
    static final int RATE = 48000;
    private static final int CHUNK = RATE / 50 * 2;   // 20 ms; below PIPE_BUF, so writes are all-or-nothing
    private static final int F_SETPIPE_SZ = 1031;
    // Small pipe = bounded lag: if Linux falls behind, chunks are dropped instead of queued.
    private static final int PIPE_BYTES = 8192;

    private final File fifo;
    private Thread thread;

    MicBridge(File fifo) { this.fifo = fifo; }

    synchronized void setActive(boolean active) {
        if (active == (thread != null)) return;
        if (active) {
            thread = new Thread(this::record, "mic");
            thread.start();
        } else {
            thread.interrupt();
            thread = null;
        }
    }

    private void record() {
        AudioRecord rec = null;
        FileDescriptor fd = null;
        try {
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            rec = new AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(min, CHUNK * 4));
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("AudioRecord did not initialize");
            // Non-blocking: fails right away (ENXIO) instead of hanging if PulseAudio is not reading.
            fd = Os.open(fifo.getPath(), OsConstants.O_WRONLY | OsConstants.O_NONBLOCK, 0);
            try { Os.fcntlInt(fd, F_SETPIPE_SZ, PIPE_BYTES); } catch (ErrnoException ignored) { }
            rec.startRecording();
            LinuxService.log("mic: on");
            byte[] buf = new byte[CHUNK];
            while (!Thread.currentThread().isInterrupted()) {
                int n = rec.read(buf, 0, buf.length);
                if (n < 0) throw new IllegalStateException("AudioRecord.read " + n);
                try {
                    if (n > 0) Os.write(fd, buf, 0, n);
                } catch (ErrnoException e) {
                    if (e.errno != OsConstants.EAGAIN) throw e;   // pipe full: drop this chunk
                }
            }
        } catch (Exception e) {
            LinuxService.log("mic: failed: " + e);
        } finally {
            if (rec != null) { try { rec.stop(); } catch (Exception ignored) { } rec.release(); }
            if (fd != null) try { Os.close(fd); } catch (ErrnoException ignored) { }
            LinuxService.log("mic: off");
        }
    }
}
