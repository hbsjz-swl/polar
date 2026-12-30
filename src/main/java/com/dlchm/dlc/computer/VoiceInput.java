package com.dlchm.dlc.computer;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.concurrent.*;

import javax.sound.sampled.*;

/** Local push-to-talk. A short silence ends the utterance. No audio files are created. */
public final class VoiceInput {
    private VoiceInput() {}

    public static String listen() throws Exception {
        String model = System.getenv("DLC_WHISPER_MODEL");
        if (model == null || !Files.isRegularFile(Path.of(model)))
            throw new IllegalStateException("请设置 DLC_WHISPER_MODEL 指向本机 whisper.cpp 模型文件");
        String binary = System.getenv("DLC_WHISPER_BIN");
        if (binary == null || !Path.of(binary).isAbsolute() || !Files.isExecutable(Path.of(binary)))
            throw new IllegalStateException("请设置 DLC_WHISPER_BIN 为 whisper-cli 可执行文件绝对路径");
        AudioFormat format = new AudioFormat(16000, 16, 1, true, false);
        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        try (TargetDataLine line = AudioSystem.getTargetDataLine(format)) {
            line.open(format);
            System.out.println("正在本机听写，停顿约 1 秒结束，最长 25 秒。");
            line.start();
            byte[] chunk = new byte[1600];
            int silence = 0;
            boolean heard = false;
            for (int i = 0; i < 500; i++) {
                int count = line.read(chunk, 0, chunk.length);
                if (count <= 0) break;
                pcm.write(chunk, 0, count);
                long sum = 0;
                for (int j = 0; j + 1 < count; j += 2) {
                    int sample = (chunk[j] & 255) | (chunk[j + 1] << 8);
                    sum += (long) sample * sample;
                }
                if (sum > 400L * 400 * count / 2) {
                    heard = true;
                    silence = 0;
                } else if (++silence >= (heard ? 22 : 120)) break;
            }
            if (!heard) throw new IOException("没有检测到语音");
        }
        byte[] audio = pcm.toByteArray();
        Process p =
                new ProcessBuilder(binary, "-m", model, "-l", "auto", "-nt", "-np", "-f", "-")
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
        try {
            var task =
                    CompletableFuture.supplyAsync(
                            () -> {
                                try (var in =
                                        new AudioInputStream(
                                                new ByteArrayInputStream(audio),
                                                format,
                                                audio.length / 2)) {
                                    try (var out = p.getOutputStream()) {
                                        AudioSystem.write(in, AudioFileFormat.Type.WAVE, out);
                                    }
                                    return new String(
                                                    p.getInputStream().readNBytes(16384),
                                                    StandardCharsets.UTF_8)
                                            .replaceAll("[\\p{Cc}\\p{Cf}]", " ")
                                            .strip();
                                } catch (IOException e) {
                                    throw new UncheckedIOException(e);
                                }
                            });
            String text = task.get(60, TimeUnit.SECONDS);
            if (!p.waitFor(2, TimeUnit.SECONDS) || p.exitValue() != 0 || text.isBlank())
                throw new IOException("本地语音识别失败，请检查 whisper-cli 和模型");
            return text;
        } finally {
            if (p.isAlive()) p.destroyForcibly();
        }
    }
}
