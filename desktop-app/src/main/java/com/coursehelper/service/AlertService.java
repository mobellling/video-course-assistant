package com.coursehelper.service;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;
import java.awt.Toolkit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 提示音播放服务（用于弹出答题窗口或视频异常卡顿时提醒用户）。
 */
public class AlertService {
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "alert-sound-thread");
        t.setDaemon(true);
        return t;
    });

    public void playQuizAlertSound() {
        executor.submit(() -> {
            try {
                playTone(880, 160, 0.35);
                Thread.sleep(90);
                playTone(1174.66, 220, 0.35);
            } catch (Exception e) {
                try {
                    Toolkit.getDefaultToolkit().beep();
                } catch (Exception ignored) {
                }
            }
        });
    }

    public void playStallAlertSound() {
        executor.submit(() -> {
            try {
                playTone(523.25, 220, 0.30);
            } catch (Exception e) {
                try {
                    Toolkit.getDefaultToolkit().beep();
                } catch (Exception ignored) {
                }
            }
        });
    }

    private void playTone(double freqHz, int durationMs, double volume) throws Exception {
        float sampleRate = 16000f;
        int numSamples = (int) (durationMs * sampleRate / 1000.0);
        byte[] buffer = new byte[numSamples];
        for (int i = 0; i < numSamples; i++) {
            double angle = 2.0 * Math.PI * i * freqHz / sampleRate;
            // 简单淡入淡出，避免爆音
            double envelope = 1.0;
            int fade = Math.min(200, numSamples / 4);
            if (i < fade) {
                envelope = (double) i / fade;
            } else if (i > numSamples - fade) {
                envelope = (double) (numSamples - i) / fade;
            }
            buffer[i] = (byte) (Math.sin(angle) * 127.0 * volume * envelope);
        }

        AudioFormat format = new AudioFormat(sampleRate, 8, 1, true, false);
        try (SourceDataLine line = AudioSystem.getSourceDataLine(format)) {
            line.open(format);
            line.start();
            line.write(buffer, 0, buffer.length);
            line.drain();
        }
    }

    public void shutdown() {
        executor.shutdownNow();
    }
}
