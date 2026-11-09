package com.vladimir.spatiallinux;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.FileDescriptor;

/**
 * Linux -> headset speakers. PulseAudio's headset_speaker sink writes raw PCM
 * (48 kHz stereo s16le) into a FIFO in the rootfs; this plays it with an AudioTrack.
 * The AudioTrack paces the reads, so the pipe is the only queue in front of it.
 * LinuxService runs it only while a Linux app has an active playback stream; the
 * rest of the time nothing reads the FIFO and the sink just waits.
 */
final class SpeakerBridge {
    static final int RATE = 48000;
    private static final int FRAME = 4;                      // 2 channels x 16 bit
    private static final int CHUNK = RATE / 50 * FRAME;      // 20 ms
    private static final int F_SETPIPE_SZ = 1031;
    private static final int PIPE_BYTES = 16384;             // ~85 ms of lag at most
    // Keep playing briefly after the last stream stops: the end of a sound is still in the pipe.
    private static final long TAIL_MS = 1000;

    private final File fifo;
    private Thread thread;
    private long stopAt = Long.MAX_VALUE;

    SpeakerBridge(File fifo) { this.fifo = fifo; }

    synchronized void setActive(boolean active) {
        if (active) {
            stopAt = Long.MAX_VALUE;
            if (thread == null) {
                thread = new Thread(this::play, "speaker");
                thread.start();
            }
        } else if (thread != null && stopAt == Long.MAX_VALUE) {
            stopAt = System.currentTimeMillis() + TAIL_MS;
        }
    }

    /** Decides under the lock, so a setActive(true) racing with the stop starts a new thread. */
    private synchronized boolean keepPlaying() {
        if (System.currentTimeMillis() < stopAt) return true;
        thread = null;
        return false;
    }

    private void play() {
        AudioTrack track = null;
        FileDescriptor fd = null;
        try {
            // Non-blocking, so neither the open nor a read can hang the thread past a stop.
            fd = Os.open(fifo.getPath(), OsConstants.O_RDONLY | OsConstants.O_NONBLOCK, 0);
            try { Os.fcntlInt(fd, F_SETPIPE_SZ, PIPE_BYTES); } catch (ErrnoException ignored) { }
            int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(Math.max(min, CHUNK * 2))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            track.play();
            LinuxService.log("speaker: on");
            byte[] buf = new byte[CHUNK];
            int pending = 0;   // bytes of an incomplete frame carried to the next read
            while (keepPlaying()) {
                int n;
                try {
                    n = Os.read(fd, buf, pending, buf.length - pending);
                } catch (ErrnoException e) {
                    if (e.errno != OsConstants.EAGAIN) throw e;
                    Thread.sleep(5);   // pipe empty for a moment
                    continue;
                }
                if (n == 0) break;   // PulseAudio closed its end
                int total = pending + n, whole = total - total % FRAME;
                if (whole > 0) track.write(buf, 0, whole);
                pending = total - whole;
                System.arraycopy(buf, whole, buf, 0, pending);
            }
        } catch (Exception e) {
            LinuxService.log("speaker: failed: " + e);
        } finally {
            synchronized (this) { if (thread == Thread.currentThread()) thread = null; }
            if (track != null) { try { track.stop(); } catch (Exception ignored) { } track.release(); }
            if (fd != null) try { Os.close(fd); } catch (ErrnoException ignored) { }
            LinuxService.log("speaker: off");
        }
    }
}
