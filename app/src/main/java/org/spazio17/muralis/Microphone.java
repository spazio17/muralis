/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Android requires the voice-recognition source without noise reduction and automatic gain control
 * (CDD 5.4.2); with gain control a quiet room is turned up.
 */
final class Microphone implements Sensors.Reading {
    private static final String TAG = "MuralisMicrophone";
    /** The rate CDD 5.4.2 requires for the voice-recognition source. */
    private static final int RATE = 44_100;
    private static final int WINDOW_MS = 500;
    private static final double SMOOTHING = 0.1;
    private static final double STEP_DB = 3;
    private static final long HEARD_MS = 3_000;
    private static final double LEAST_RANGE_DB = 10;
    /** The bottom of 16-bit audio. */
    static final double FLOOR_DB = -90;

    /**
     * One listener thread's own flag: after a quick stop and start, the old thread, still inside a
     * blocking read, must not see the new thread's "running".
     */
    private static final class Session {
        volatile boolean running = true;
        volatile AudioRecord recorder;
    }

    private Session session;
    private Thread thread;
    private volatile long retryAtMs;
    private static final long RETRY_MS = 15_000;
    private final Context context;
    private volatile double windowDb = Double.NaN;
    private volatile Runnable onSample;
    private volatile double smoothDb = Double.NaN;
    private volatile double shownDb = Double.NaN;
    private final java.util.ArrayDeque<double[]> recent = new java.util.ArrayDeque<>();
    private volatile double quietDb = FLOOR_DB;
    private volatile double loudDb = 0;
    private volatile boolean calibrated;

    Microphone(Context context) {
        this.context = context;
        loadCalibration();
    }

    private void loadCalibration() {
        try {
            double quiet = Double.parseDouble(
                    KioskConfig.sensorOption(context, "microphone_quiet_db", ""));
            double loud = Double.parseDouble(
                    KioskConfig.sensorOption(context, "microphone_loud_db", ""));
            if (loud - quiet >= LEAST_RANGE_DB) {
                quietDb = quiet;
                loudDb = loud;
                calibrated = true;
                return;
            }
        } catch (NumberFormatException none) {
        }
        quietDb = FLOOR_DB;
        loudDb = 0;
        calibrated = false;
    }

    private int levelOf(double db) {
        return (int) Math.max(0, Math.min(100,
                Math.round((db - quietDb) / (loudDb - quietDb) * 100)));
    }

    synchronized void start() {
        if (session != null && session.running) {
            return;
        }
        if (android.os.SystemClock.elapsedRealtime() < retryAtMs) {
            return;
        }
        final Session mine = new Session();
        session = mine;
        thread = new Thread(() -> listen(mine), "MuralisMicrophone");
        thread.setDaemon(true);
        thread.start();
    }

    synchronized void stop() {
        if (session != null) {
            session.running = false;
            AudioRecord recorder = session.recorder;
            if (recorder != null) {
                try {
                    // Unblocks the read on the listener thread, which then lets the recorder go.
                    recorder.stop();
                } catch (IllegalStateException notRecording) {
                }
            }
            session = null;
        }
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(1_000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        windowDb = Double.NaN;
        smoothDb = Double.NaN;
        shownDb = Double.NaN;
        synchronized (recent) {
            recent.clear();
        }
    }

    synchronized boolean running() {
        return session != null && session.running;
    }

    private void listen(Session mine) {
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        int window = RATE * WINDOW_MS / 1000;
        short[] buffer = new short[Math.max(window, min / 2)];
        AudioRecord recorder = open(mine, Math.max(min, buffer.length * 2));
        if (recorder == null) {
            mine.running = false;
            retryAtMs = android.os.SystemClock.elapsedRealtime() + RETRY_MS;
            return;
        }
        mine.recorder = recorder;
        try {
            recorder.startRecording();
            if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                // Every way out that is not a stop waits before the next recorder, or another app
                // holding the microphone means a new one on every tick.
                Log.w(TAG, "The microphone would not record");
                mine.running = false;
                retryAtMs = android.os.SystemClock.elapsedRealtime() + RETRY_MS;
                return;
            }
            int empty = 0;
            while (mine.running) {
                int read = recorder.read(buffer, 0, window);
                if (read < 0) {
                    Log.w(TAG, "The microphone stopped answering: " + read);
                    mine.running = false;
                    retryAtMs = android.os.SystemClock.elapsedRealtime() + RETRY_MS;
                    break;
                }
                if (read == 0) {
                    if (++empty >= 10) {
                        // Five seconds of nothing from a recorder that says it records: the input
                        // went elsewhere, and a new one gets it back.
                        Log.w(TAG, "The microphone went quiet");
                        mine.running = false;
                        retryAtMs = android.os.SystemClock.elapsedRealtime() + RETRY_MS;
                        break;
                    }
                    Thread.sleep(WINDOW_MS);
                    continue;
                }
                empty = 0;
                double sum = 0;
                for (int index = 0; index < read; index++) {
                    sum += (double) buffer[index] * buffer[index];
                }
                double rms = Math.sqrt(sum / read);
                double db = rms <= 1 ? FLOOR_DB : 20 * Math.log10(rms / 32768.0);
                if (mine.running) {
                    hear(db);
                }
            }
        } catch (InterruptedException ended) {
        } catch (RuntimeException failed) {
            Log.w(TAG, "The microphone stopped", failed);
            mine.running = false;
            retryAtMs = android.os.SystemClock.elapsedRealtime() + RETRY_MS;
        } finally {
            try {
                recorder.stop();
            } catch (IllegalStateException notRecording) {
            }
            recorder.release();
        }
    }

    private void hear(double db) {
        windowDb = db;
        Runnable listener = onSample;
        if (listener != null) {
            listener.run();
        }
        double smooth = Double.isNaN(smoothDb) ? db : smoothDb + SMOOTHING * (db - smoothDb);
        smoothDb = smooth;
        double before = shownDb;
        int level = levelOf(smooth);
        // To the ends exactly, so a room that falls silent reads 0.
        if (Double.isNaN(before) || Math.abs(smooth - before) >= STEP_DB
                || (level != levelOf(before) && (level == 0 || level == 100))) {
            shownDb = smooth;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        synchronized (recent) {
            recent.addLast(new double[] {now, db});
            while (!recent.isEmpty() && now - recent.peekFirst()[0] > HEARD_MS) {
                recent.removeFirst();
            }
        }
    }

    private double heardDb() {
        long now = android.os.SystemClock.elapsedRealtime();
        double power = 0;
        int count = 0;
        synchronized (recent) {
            for (double[] one : recent) {
                if (now - one[0] <= HEARD_MS) {
                    power += Math.pow(10, one[1] / 10);
                    count++;
                }
            }
        }
        return count < 2 ? Double.NaN : 10 * Math.log10(power / count);
    }

    String calibrate(String step) {
        switch (step == null ? "" : step) {
            case "reset":
                KioskConfig.edit(context).removeSensorOption("microphone_quiet_db")
                        .removeSensorOption("microphone_loud_db")
                        .removeSensorOption("microphone_quiet_heard").apply();
                loadCalibration();
                return null;
            case "quiet": {
                double quiet = heardDb();
                if (Double.isNaN(quiet)) {
                    return "the microphone has not heard anything in the last seconds";
                }
                KioskConfig.edit(context)
                        .sensorOption("microphone_quiet_heard", Double.toString(quiet)).apply();
                return null;
            }
            case "loud": {
                double quiet;
                try {
                    quiet = Double.parseDouble(
                            KioskConfig.sensorOption(context, "microphone_quiet_heard", ""));
                } catch (NumberFormatException none) {
                    return "measure the quiet room first";
                }
                double loud = heardDb();
                if (Double.isNaN(loud)) {
                    return "the microphone has not heard anything in the last seconds";
                }
                KioskConfig.edit(context).removeSensorOption("microphone_quiet_heard").apply();
                if (loud - quiet < LEAST_RANGE_DB) {
                    return "the quiet room and the loud sound were too alike";
                }
                KioskConfig.edit(context)
                        .sensorOption("microphone_quiet_db", String.format(java.util.Locale.ROOT,
                                "%.1f", quiet))
                        .sensorOption("microphone_loud_db", String.format(java.util.Locale.ROOT,
                                "%.1f", loud))
                        .apply();
                loadCalibration();
                Log.i(TAG, String.format(java.util.Locale.ROOT,
                        "Microphone calibrated: quiet %.1f dB, loud %.1f dB", quiet, loud));
                return null;
            }
            default:
                return "the step must be quiet, loud or reset";
        }
    }

    /**
     * Asked several times: switched off and on, the old thread is still letting go of the
     * microphone.
     */
    private AudioRecord open(Session mine, int bufferBytes) {
        for (int attempt = 0; attempt < 6 && mine.running; attempt++) {
            AudioRecord recorder;
            try {
                recorder = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes);
            } catch (IllegalArgumentException | SecurityException refused) {
                Log.w(TAG, "The microphone would not open", refused);
                return null;
            }
            if (recorder.getState() == AudioRecord.STATE_INITIALIZED) {
                return recorder;
            }
            recorder.release();
            try {
                Thread.sleep(WINDOW_MS);
            } catch (InterruptedException ended) {
                return null;
            }
        }
        Log.w(TAG, "The microphone did not initialise");
        return null;
    }

    @Override
    public void fill(JSONObject one) throws JSONException {
        double db = shownDb;
        one.put("value", Double.isNaN(db) ? JSONObject.NULL : levelOf(db));
        one.put("calibrated", calibrated);
    }

    @Override
    public Automations.Sample sample() {
        double db = windowDb;
        return Double.isNaN(db) ? null : Automations.Sample.of(levelOf(db));
    }

    @Override
    public void onSample(Runnable listener) {
        onSample = listener;
    }

    @Override
    public boolean feedsItself() {
        return true;
    }
}
