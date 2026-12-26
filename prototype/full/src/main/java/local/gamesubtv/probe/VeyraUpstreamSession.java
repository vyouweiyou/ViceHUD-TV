package local.gamesubtv.probe;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.os.Build;
import android.util.Log;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

import org.json.JSONObject;

import java.io.File;
import java.util.Iterator;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/** Android owns capture and lifecycle. The embedded Veyra worker owns all recognition. */
public final class VeyraUpstreamSession {
    private static final String TAG = "GameSubUpstream";
    private static final ReentrantLock SESSION = new ReentrantLock();
    private static final int SAMPLES_PER_SECOND = 96_000;

    private static final class Packet {
        final byte[] pcm;
        final long endNs, sequence;

        Packet(short[] samples, int count, long endNs, long sequence) {
            byte[] bytes = new byte[count * 2];
            for (int i = 0; i < count; i++) {
                bytes[i * 2] = (byte) samples[i];
                bytes[i * 2 + 1] = (byte) (samples[i] >>> 8);
            }
            pcm = bytes;
            this.endNs = endNs;
            this.sequence = sequence;
        }
    }

    private static final class Packetizer {
        private final short[] block = new short[SAMPLES_PER_SECOND / 10];
        private final LinkedBlockingDeque<Packet> queue;
        private long sequence;
        private int written;

        Packetizer(LinkedBlockingDeque<Packet> queue) {
            this.queue = queue;
        }

        void accept(short[] samples, int count) {
            long endNs = System.nanoTime();
            for (int at = 0; at < count;) {
                int copy = Math.min(block.length - written, count - at);
                System.arraycopy(samples, at, block, written, copy);
                at += copy;
                written += copy;
                if (written == block.length) {
                    long blockEnd = endNs - (count - at) * 1_000_000_000L / SAMPLES_PER_SECOND;
                    Packet packet = new Packet(block, written, blockEnd, ++sequence);
                    while (!queue.offerLast(packet)) queue.pollFirst();
                    written = 0;
                }
            }
        }
    }

    public static synchronized Python python(Context context) {
        if (!Python.isStarted()) {
            Python.start(new AndroidPlatform(context.getApplicationContext()));
        }
        return Python.getInstance();
    }

    public static void run(Context context, File root, AudioDeviceInfo input, Consumer<JSONObject> snapshot,
            Consumer<String> status) {
        run(context, root, input, snapshot, status, true);
    }

    public static void run(Context context, File root, AudioDeviceInfo input, Consumer<JSONObject> snapshot,
            Consumer<String> status, boolean mediaStereoFilter) {
        try {
            SESSION.lockInterruptibly();
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return;
        }
        try {
            runLocked(context, root, input, snapshot, status, mediaStereoFilter);
        } finally {
            SESSION.unlock();
        }
    }

    private static void runLocked(Context context, File root, AudioDeviceInfo input, Consumer<JSONObject> snapshot,
            Consumer<String> status, boolean mediaStereoFilter) {
        PyObject session = null;
        Thread capture = null;
        try {
            status.accept("正在启动本地识别引擎…");
            // Compensate for this display's attenuated HDMI capture stream without raising
            // its +-1 LSB digital silence floor above Veyra's -65 dB silence_db threshold:
            // 1 LSB * 12 / 32768 = -68.7 dB (silent), while >= 2 LSB = -62.7 dB (audible).
            double inputGain = "beekeeper".equals(Build.DEVICE) ? 12.0 : 1.0;
            session = python(context).getModule("android_gamesub").callAttr("Session", root.getPath(),
                    context.getApplicationInfo().nativeLibraryDir, inputGain, mediaStereoFilter);
            waitForResources(session);
            LinkedBlockingDeque<Packet> queue = new LinkedBlockingDeque<>(30);
            AtomicReference<String> ended = new AtomicReference<>();
            capture = new Thread(() -> {
                try {
                    ended.set(HdmiPcmCheck.capture(input, new Packetizer(queue)::accept));
                } catch (RuntimeException failure) {
                    Log.w(TAG, "capture_failed", failure);
                    ended.set("HDMI 音频采集失败");
                }
            }, "GameSub HDMI PCM");
            capture.setPriority(Thread.NORM_PRIORITY + 1);
            Thread.currentThread().setPriority(Thread.NORM_PRIORITY + 1);
            capture.start();
            status.accept("本地四库已就绪");
            long previous = 0;
            long nextDiagnostic = System.nanoTime();
            while (!Thread.currentThread().isInterrupted()) {
                String reason = ended.get();
                if (reason != null) {
                    status.accept(reason);
                    return;
                }
                Packet packet = queue.pollFirst(25, TimeUnit.MILLISECONDS);
                while (packet != null) {
                    session.callAttr("push_bytes", packet.pcm, packet.endNs, packet.sequence != previous + 1);
                    previous = packet.sequence;
                    packet = queue.pollFirst();
                }
                PyObject update = session.callAttr("tick");
                if (update != null) snapshot.accept(new JSONObject(update.toJava(String.class)));
                long now = System.nanoTime();
                if (now >= nextDiagnostic) {
                    Log.i(TAG, "worker " + session.callAttr("diagnostics").toJava(String.class));
                    nextDiagnostic = now + TimeUnit.SECONDS.toNanos(10);
                }
            }
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
        } catch (Exception | LinkageError error) {
            Log.e(TAG, "upstream_session_failed", error);
            status.accept("Veyra 完整识别未能启动或已停止");
        } finally {
            if (capture != null) capture.interrupt();
            snapshot.accept(null);
            if (session != null) {
                try {
                    session.callAttr("close");
                } catch (RuntimeException closeError) {
                    Log.w(TAG, "upstream_close_failed", closeError);
                }
            }
        }
    }

    private static void waitForResources(PyObject session) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(100);
        while (!Thread.currentThread().isInterrupted() && System.nanoTime() < deadline) {
            session.callAttr("tick");
            JSONObject report = new JSONObject(session.callAttr("diagnostics").toJava(String.class));
            JSONObject channels = report.getJSONObject("channels");
            boolean ready = channels.length() == 4;
            for (Iterator<String> ids = channels.keys(); ids.hasNext();) {
                ready &= channels.getJSONObject(ids.next()).optBoolean("ready");
            }
            if (ready) return;
            Thread.sleep(250);
        }
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        throw new IllegalStateException("等待 Veyra 四库加载超时");
    }

    private VeyraUpstreamSession() {}
}
