package local.gamesubtv.probe;

import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

/** Foreground diagnostic. Reports routing and aggregate levels, never saves samples. */
final class HdmiPcmCheck {
    private static final String TAG = "GameSubHdmiPcm";
    private static final int RATE = 48_000;
    private static final int CHANNELS = 2;
    private static final long ROUTE_TIMEOUT_MS = 400;
    private static final long SAMPLE_MS = 14_000;

    static AudioDeviceInfo findInput(AudioManager manager) {
        AudioDeviceInfo hdmi = null;
        for (AudioDeviceInfo input : manager.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            if (input.isSource() && input.getType() == AudioDeviceInfo.TYPE_HDMI) {
                if (hdmi == null) {
                    hdmi = input;
                }
                Log.i(TAG, "hdmi_input id=" + input.getId());
            }
        }
        if (hdmi == null) {
            Log.i(TAG, "no_public_hdmi_input");
        }
        return hdmi;
    }

    static String measure(AudioDeviceInfo hdmi) {
        return withInput(hdmi, HdmiPcmCheck::sample);
    }

    interface PcmSink {
        void accept(short[] samples, int count);
    }

    private interface Reader {
        String read(AudioRecord record, AudioDeviceInfo device) throws InterruptedException;
    }

    static String capture(AudioDeviceInfo hdmi, PcmSink sink) {
        return withInput(hdmi, (record, device) -> {
            short[] buffer = new short[960 * CHANNELS];
            long lastPcm = SystemClock.elapsedRealtime();
            while (!Thread.currentThread().isInterrupted()) {
                if (!samePort(record.getRoutedDevice(), device)) return "HDMI 音频路由已变化";
                int count = record.read(buffer, 0, buffer.length, AudioRecord.READ_NON_BLOCKING);
                if (count < 0 || count % CHANNELS != 0) return "HDMI 音频读取失败，状态 " + count;
                if (!samePort(record.getRoutedDevice(), device)) return "HDMI 音频路由已变化";
                if (count > 0) {
                    lastPcm = SystemClock.elapsedRealtime();
                    sink.accept(buffer, count);
                } else {
                    if (SystemClock.elapsedRealtime() - lastPcm > 3_500) return "HDMI 音频停止送达";
                    Thread.sleep(10);
                }
            }
            return "已停止";
        });
    }

    private static String withInput(AudioDeviceInfo hdmi, Reader reader) {
        int minBuffer = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minBuffer <= 0) {
            return "48 kHz PCM 无法初始化";
        }
        AudioRecord record = null;
        try {
            AudioFormat format = new AudioFormat.Builder().setSampleRate(RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build();
            record = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.DEFAULT)
                    .setAudioFormat(format).setBufferSizeInBytes(Math.max(minBuffer, 8192)).build();
            if (record.getState() != AudioRecord.STATE_INITIALIZED || !record.setPreferredDevice(hdmi)) {
                return "录音器未接受 HDMI 端口";
            }
            record.startRecording();
            long routeDeadline = SystemClock.elapsedRealtime() + ROUTE_TIMEOUT_MS;
            AudioDeviceInfo route;
            while ((route = record.getRoutedDevice()) == null && !Thread.currentThread().isInterrupted()
                    && SystemClock.elapsedRealtime() < routeDeadline) {
                Thread.sleep(20);
            }
            if (!samePort(route, hdmi)) {
                Log.i(TAG, "route_mismatch " + (route == null ? "none" : "type=" + route.getType()));
                return "系统未把录音路由到 HDMI，已停止";
            }
            Log.i(TAG, "hdmi_route_confirmed id=" + route.getId());
            if (Build.VERSION.SDK_INT >= 29) {
                AudioRecordingConfiguration config = record.getActiveRecordingConfiguration();
                if (config != null) {
                    Log.i(TAG, "record_config client_silenced=" + config.isClientSilenced()
                            + " client_channels=" + config.getClientFormat().getChannelCount()
                            + " device_channels=" + config.getFormat().getChannelCount());
                }
            }
            return reader.read(record, hdmi);
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return "已停止";
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "capture_unavailable", unavailable);
            return "系统拒绝或无法打开 HDMI PCM";
        } finally {
            if (record != null) {
                try {
                    if (record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                        record.stop();
                    }
                } finally {
                    record.release();
                }
            }
        }
    }

    private static String sample(AudioRecord record, AudioDeviceInfo hdmi) throws InterruptedException {
        short[] buffer = new short[960 * CHANNELS];
        long started = SystemClock.elapsedRealtime();
        long deadline = started + SAMPLE_MS;
        long nextReport = started + 1_000;
        Levels total = new Levels();
        Levels window = new Levels();
        Tone tone997 = new Tone(997);
        Tone tone1499 = new Tone(1499);
        int second = 0;
        while (!Thread.currentThread().isInterrupted() && SystemClock.elapsedRealtime() < deadline) {
            if (!samePort(record.getRoutedDevice(), hdmi)) {
                return "采样期间路由已变化，结果无效";
            }
            int count = record.read(buffer, 0, buffer.length, AudioRecord.READ_NON_BLOCKING);
            if (count < 0) {
                return "HDMI PCM 读取失败，状态 " + count;
            }
            if (!samePort(record.getRoutedDevice(), hdmi)) {
                return "采样期间路由已变化，结果无效";
            }
            total.add(buffer, count);
            window.add(buffer, count);
            for (int i = 0; i + 1 < count; i += CHANNELS) {
                float center = (buffer[i] + buffer[i + 1]) * .5f;
                tone997.add(center);
                tone1499.add(center);
            }
            if (SystemClock.elapsedRealtime() >= nextReport) {
                Log.i(TAG, "pcm_second=" + ++second + " frames=" + window.frames()
                        + " peak=" + window.peak + " rms=" + window.rms()
                        + " tone997=" + tone997.amplitude() + " tone1499=" + tone1499.amplitude());
                window = new Levels();
                tone997.reset();
                tone1499.reset();
                nextReport += 1_000;
            }
            if (count == 0) {
                Thread.sleep(10);
            }
        }
        if (Thread.currentThread().isInterrupted()) {
            return "已停止";
        }
        Log.i(TAG, "pcm_result frames=" + total.frames() + " peak=" + total.peak + " rms=" + total.rms());
        return "HDMI PCM 帧数 " + total.frames() + "，峰值 " + total.peak + "，RMS " + total.rms();
    }

    private static final class Tone {
        private final double coefficient;
        private double previous;
        private double older;
        private long count;

        Tone(int hz) {
            coefficient = 2 * Math.cos(2 * Math.PI * hz / RATE);
        }

        void add(float sample) {
            double next = sample + coefficient * previous - older;
            older = previous;
            previous = next;
            count++;
        }

        int amplitude() {
            double power = previous * previous + older * older - coefficient * previous * older;
            return count == 0 ? 0 : (int) Math.round(2 * Math.sqrt(Math.max(0, power)) / count);
        }

        void reset() {
            count = 0;
            older = 0;
            previous = 0;
        }
    }

    private static final class Levels {
        private long samples;
        private long energy;
        private int peak;

        void add(short[] buffer, int count) {
            for (int i = 0; i < count; i++) {
                int value = buffer[i];
                peak = Math.max(peak, Math.abs(value));
                energy += (long) value * value;
            }
            samples += count;
        }

        long frames() {
            return samples / CHANNELS;
        }

        int rms() {
            return samples == 0 ? 0 : (int) Math.sqrt((double) energy / samples);
        }
    }

    private static boolean samePort(AudioDeviceInfo actual, AudioDeviceInfo preferred) {
        return actual != null && actual.getType() == AudioDeviceInfo.TYPE_HDMI
                && actual.getId() == preferred.getId();
    }

    private HdmiPcmCheck() {}
}
