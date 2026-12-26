package local.gamesubtv.probe;

import android.media.AudioDeviceInfo;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Collections;
import java.util.function.Consumer;

/** One HDMI capture, with independent analysis so police discovery cannot block lyrics. */
final class VeyraLiveSession {
    private static final int SAMPLES_PER_SECOND = 96_000;
    private final short[] ring = new short[VeyraMusic.WINDOW_SAMPLES];
    private final Map<String, JSONObject> channels = new LinkedHashMap<>();
    private final Consumer<JSONObject> snapshot;
    private int write;
    private long captured;
    private boolean stopped;

    private static final class Window {
        final long samplesSeen;
        final short[] pcm;

        Window(long samplesSeen, short[] pcm) {
            this.samplesSeen = samplesSeen;
            this.pcm = pcm;
        }
    }

    VeyraLiveSession(Consumer<JSONObject> snapshot) {
        this.snapshot = snapshot;
    }

    void run(File root, AudioDeviceInfo input, Consumer<String> status) {
        Thread music = worker(root, status, 6, 2.5, .5, "music");
        Thread speech = worker(root, status, 2.35, 1.5, .5, "radio", "npc");
        Thread police = worker(root, status, 2.35, 1.5, .25, "police_unified");
        music.start();
        speech.start();
        police.start();
        try {
            String reason = HdmiPcmCheck.capture(input, this::append);
            if (!Thread.currentThread().isInterrupted()) status.accept(reason);
        } finally {
            synchronized (this) {
                stopped = true;
                notifyAll();
            }
            music.interrupt();
            speech.interrupt();
            police.interrupt();
            snapshot.accept(null);
        }
    }

    private Thread worker(File root, Consumer<String> status, double window, double warmup, double interval,
            String... ids) {
        return new Thread(() -> {
            Map<String, VeyraMusic> engines = new LinkedHashMap<>();
            try {
                for (String id : ids) {
                    if (Thread.currentThread().isInterrupted()) return;
                    try {
                        engines.put(id, new VeyraMusic(root, id));
                        Log.i("GameSubLive", "resource_ready id=" + id);
                    } catch (Exception error) {
                        reportFailure(status, id, error);
                    }
                }
                long last = 0;
                while (!engines.isEmpty()) {
                    Window input = nextWindow(last, window, warmup, interval);
                    if (input == null) return;
                    last = input.samplesSeen;
                    Set<Integer> query = VeyraMusic.silent(input.pcm) ? Collections.emptySet()
                            : VeyraLandmarks.query(VeyraLandmarks.resampleStereo(input.pcm));
                    List<String> failed = new ArrayList<>();
                    Map<String, JSONObject> result = new LinkedHashMap<>();
                    for (Map.Entry<String, VeyraMusic> engine : engines.entrySet()) {
                        String id = engine.getKey();
                        if (Thread.currentThread().isInterrupted()) return;
                        try {
                            result.put(id, engine.getValue().observe(query, input.pcm.length / (double) SAMPLES_PER_SECOND,
                                    input.samplesSeen / 2));
                            if ("police_unified".equals(id)) result.put("policeStatus", engine.getValue().policeStatus());
                        } catch (Exception error) {
                            reportFailure(status, id, error);
                            failed.add(id);
                            result.put(id, null);
                            if ("police_unified".equals(id)) result.put("policeStatus", null);
                        }
                    }
                    for (String id : failed) engines.remove(id).close();
                    publish(result, input.samplesSeen);
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } finally {
                for (VeyraMusic engine : engines.values()) engine.close();
            }
        }, "GameSub Veyra " + ids[0]);
    }

    private static void reportFailure(Consumer<String> status, String id, Exception error) {
        Log.w("GameSubLive", "resource_failed id=" + id, error);
        status.accept("Veyra " + id + " 无法启动 · " + error.getMessage());
    }

    private synchronized Window nextWindow(long last, double length, double warmup, double interval)
            throws InterruptedException {
        while (!stopped && (captured < warmup * SAMPLES_PER_SECOND || captured - last < interval * SAMPLES_PER_SECOND)) {
            wait();
        }
        if (stopped || Thread.currentThread().isInterrupted()) return null;
        int count = (int) Math.min(captured, Math.round(length * SAMPLES_PER_SECOND));
        short[] window = new short[count];
        int start = (write - count + ring.length) % ring.length;
        int head = Math.min(count, ring.length - start);
        System.arraycopy(ring, start, window, 0, head);
        System.arraycopy(ring, 0, window, head, count - head);
        return new Window(captured, window);
    }

    private synchronized void publish(Map<String, JSONObject> result, long samplesSeen) {
        if (stopped) return;
        boolean stale = captured - samplesSeen > 2L * SAMPLES_PER_SECOND;
        for (Map.Entry<String, JSONObject> entry : result.entrySet()) {
            if (stale || entry.getValue() == null) channels.remove(entry.getKey());
            else channels.put(entry.getKey(), entry.getValue());
        }
        JSONObject music = channels.get("music");
        JSONArray captions = new JSONArray();
        for (String id : new String[]{"radio", "npc", "police_unified"}) {
            JSONObject item = channels.get(id);
            if (item != null) captions.put(item);
        }
        try {
            snapshot.accept(new JSONObject().put("music", music)
                    .put("caption", new JSONObject().put("channels", captions))
                    .put("policeStatus", channels.get("policeStatus"))
                    .put("timeSeconds", captured / (double) SAMPLES_PER_SECOND));
        } catch (JSONException invalid) {
            throw new IllegalStateException(invalid);
        }
    }

    private synchronized void append(short[] samples, int count) {
        int head = Math.min(count, ring.length - write);
        System.arraycopy(samples, 0, ring, write, head);
        System.arraycopy(samples, head, ring, 0, count - head);
        write = (write + count) % ring.length;
        captured += count;
        notifyAll();
    }
}
