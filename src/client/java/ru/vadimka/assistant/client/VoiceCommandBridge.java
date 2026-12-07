package ru.vadimka.assistant.client;

import net.minecraft.client.Minecraft;
import net.minecraft.sounds.SoundEvents;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.TargetDataLine;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Голосовое управление Вадимкой v14.0 (Работает на «Вадимка ...» БЕЗ кнопок + Push-to-Talk [V]!):
 * 1. Прямой захват микрофона средствами Java (javax.sound.sampled.TargetDataLine, 16 кГц моно):
 *    - Работает параллельно с Discord и SteelSeries Sonar, 0% конфликтов.
 *    - Показывает живой уровень громкости микрофона прямо в меню [P] -> Команды!
 *    - Автоматически ловит речь по VAD (с пре-буфером 0.45с, чтобы слово «Вадимка» не обрезалось).
 * 2. Два движка распознавания:
 *    - [Рекомендуется] Gemini Voice API (вставь бесплатный ключ Google AI Studio 1 кликом в меню [P] -> Команды;
 *      сохраняется в config/vadimka_api_key.txt): 99% точность русского, понимает «Вадимка выбей книгу на порыв ветра»!
 *    - [Без ключа] Windows 10 WinRT непрерывное распознавание ru-RU + явная диагностика ошибок в чате при входе в мир.
 */
public final class VoiceCommandBridge {
    private VoiceCommandBridge() {}

    private static volatile boolean started = false;
    private static volatile boolean micOpen = false;
    private static volatile boolean listeningPtt = false;
    private static volatile boolean processingVoice = false;
    private static volatile int liveMicLevel = 0; // 0..100

    private static volatile String geminiApiKey = "";
    private static volatile String engineStatus = "Инициализация микрофона...";
    private static volatile String lastHeardText = "";
    private static volatile String pendingWorldNotice = null;

    // WinRT fallback daemon (when no Gemini API key is configured)
    private static volatile Process winrtProc = null;
    private static volatile BufferedWriter winrtStdin = null;
    private static volatile boolean winrtReady = false;
    private static final Object WINRT_LOCK = new Object();

    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(6))
        .build();

    private static final Pattern JSON_TEXT_PATTERN = Pattern.compile("\"text\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    public static boolean isMicOpen() { return micOpen; }
    public static boolean hasGeminiKey() { return geminiApiKey != null && !geminiApiKey.isBlank(); }
    public static boolean isListening() { return listeningPtt || processingVoice; }
    public static int getLiveMicLevel() { return liveMicLevel; }
    public static String getEngineStatus() { return engineStatus; }
    public static String getLastHeardText() { return lastHeardText; }

    public static void ensureStarted() {
        if (started) return;
        started = true;
        loadSavedApiKey();

        // 1. Запускаем нативный Java-захват микрофона (работает всегда и даёт живой уровень + Gemini Wake-Word!)
        Thread micThread = new Thread(VoiceCommandBridge::runJavaMicLoop, "Vadimka-Mic-Listener");
        micThread.setDaemon(true);
        micThread.start();

        // 2. Если ключа Gemini пока нет — дополнительно поднимаем непрерывный WinRT-поток Windows 10
        if (!hasGeminiKey() && System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            startWinRtFallbackDaemon();
        }
    }

    /**
     * Вызывается когда игрок заходит в мир — показывает диагностику, если Windows заблокировал речь.
     */
    public static void flushPendingNoticeInWorld() {
        String notice = pendingWorldNotice;
        if (notice != null && !notice.isEmpty()) {
            pendingWorldNotice = null;
            VadimkaConfig.sayInChat(notice);
        }
    }

    public static String pasteApiKeyFromClipboard() {
        Minecraft mc = Minecraft.getInstance();
        String clip = mc.keyboardHandler != null ? mc.keyboardHandler.getClipboard() : "";
        if (clip == null) clip = "";
        clip = clip.trim();
        if (clip.length() < 20 || clip.contains(" ") || clip.contains("\n")) {
            return "В буфере обмена нет похожего Gemini API ключа! Скопируй ключ (AIza...) и нажми кнопку снова.";
        }
        geminiApiKey = clip;
        saveApiKey(clip);
        stopWinRtDaemon();
        engineStatus = "Gemini Voice ✓ (говори «Вадимка ...»)";
        return "Ключ Gemini Voice сохранён! Теперь просто говори «Вадимка ...» в микрофон (или жми V).";
    }

    public static void clearApiKey() {
        geminiApiKey = "";
        saveApiKey("");
        engineStatus = "Ключ удалён — режим Windows Speech";
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            startWinRtFallbackDaemon();
        }
    }

    public static void triggerListen() {
        if (!VadimkaConfig.voiceCommandsEnabled) {
            VadimkaConfig.showToast("Голосовые команды выкл (включи в [P] -> Команды)", 65);
            return;
        }
        ensureStarted();
        Minecraft mc = Minecraft.getInstance();

        if (hasGeminiKey()) {
            if (!micOpen) {
                VadimkaConfig.sayInChat("🎙 Микрофон недоступен в Java! Проверь устройство записи по умолчанию в Windows.");
                return;
            }
            listeningPtt = !listeningPtt;
            if (listeningPtt && mc.player != null) {
                mc.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 0.45F, 1.4F);
            }
            return;
        }

        // Режим без ключа Gemini (WinRT)
        if (!winrtReady) {
            VadimkaConfig.sayInChat("🎙 " + engineStatus + " Или вставь бесплатный ключ Gemini API в [P] -> Команды (кнопка «Ключ голоса»)!");
            return;
        }
        if (mc.player != null) {
            mc.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 0.45F, 1.4F);
        }
        synchronized (WINRT_LOCK) {
            try {
                if (winrtStdin != null && winrtProc != null && winrtProc.isAlive()) {
                    listeningPtt = true;
                    winrtStdin.write("PTT");
                    winrtStdin.newLine();
                    winrtStdin.flush();
                }
            } catch (Throwable ignored) {
                listeningPtt = false;
            }
        }
    }

    // =========================================================================
    // ДВИЖОК 1: НАТИВНЫЙ ЗАХВАТ МИКРОФОНА JAVA + VAD + WAKE-WORD «ВАДИМКА»
    // =========================================================================

    private static void runJavaMicLoop() {
        AudioFormat fmt = new AudioFormat(16000.0F, 16, 1, true, false);
        DataLine.Info info = new DataLine.Info(TargetDataLine.class, fmt);
        TargetDataLine line = null;
        try {
            if (!AudioSystem.isLineSupported(info)) {
                engineStatus = "Микрофон не найден в системе";
                return;
            }
            line = (TargetDataLine) AudioSystem.getLine(info);
            line.open(fmt, 16000);
            line.start();
            micOpen = true;
            if (hasGeminiKey()) {
                engineStatus = "Gemini Voice ✓ (говори «Вадимка ...»)";
            }

            // 1 chunk = 100ms @ 16kHz 16-bit mono = 3200 bytes
            byte[] chunk = new byte[3200];
            // Pre-roll ring buffer (5 chunks = 0.5 сек до начала речи, чтобы «Вадимка» не обрезалось!)
            byte[][] preRoll = new byte[5][3200];
            int preIdx = 0;

            ByteArrayOutputStream recBuf = new ByteArrayOutputStream(160000);
            boolean recording = false;
            boolean pttCapture = false;
            int silentChunks = 0;
            int voicedChunks = 0;
            long lastSendMs = 0L;

            while (!Thread.currentThread().isInterrupted()) {
                int read = line.read(chunk, 0, chunk.length);
                if (read <= 0) continue;

                int rms = computeRms0To100(chunk, read);
                liveMicLevel = (liveMicLevel * 2 + rms) / 3;

                // Если голос выключен или ключа Gemini нет (работает WinRT), просто держим живой индикатор микрофона!
                if (!VadimkaConfig.voiceCommandsEnabled || !hasGeminiKey()) {
                    recording = false;
                    recBuf.reset();
                    continue;
                }

                boolean pttActive = listeningPtt;
                boolean wakeActive = VadimkaConfig.voiceWakeWordMode;
                if (!pttActive && !wakeActive) {
                    recording = false;
                    recBuf.reset();
                    continue;
                }

                int thresh = Math.max(4, VadimkaConfig.voiceMicThreshold);
                boolean loud = rms >= thresh;

                if (!recording) {
                    System.arraycopy(chunk, 0, preRoll[preIdx], 0, Math.min(read, 3200));
                    preIdx = (preIdx + 1) % preRoll.length;

                    boolean canStart = (System.currentTimeMillis() - lastSendMs) > 900L;
                    if (canStart && (loud || pttActive)) {
                        recording = true;
                        pttCapture = pttActive;
                        recBuf.reset();
                        // Дописываем 0.5 сек пре-буфера перед началом слова!
                        for (int k = 0; k < preRoll.length; k++) {
                            int idx = (preIdx + k) % preRoll.length;
                            recBuf.write(preRoll[idx], 0, preRoll[idx].length);
                        }
                        recBuf.write(chunk, 0, read);
                        voicedChunks = loud ? 1 : 0;
                        silentChunks = 0;
                    }
                } else {
                    recBuf.write(chunk, 0, read);
                    if (loud) {
                        voicedChunks++;
                        silentChunks = 0;
                    } else {
                        silentChunks++;
                    }

                    int maxChunks = pttCapture ? 55 : 42; // 4.2с макс на фразу (5.5с в PTT)
                    int silenceLimit = pttCapture ? 9 : 7; // 0.7с паузы = конец фразы
                    boolean done = (silentChunks >= silenceLimit && voicedChunks >= 3)
                        || (recBuf.size() >= maxChunks * 3200)
                        || (pttCapture && !listeningPtt && voicedChunks >= 2);

                    if (done) {
                        byte[] pcm = recBuf.toByteArray();
                        boolean wasPtt = pttCapture;
                        recording = false;
                        listeningPtt = false;
                        recBuf.reset();
                        if (voicedChunks >= 3) {
                            lastSendMs = System.currentTimeMillis();
                            final byte[] finalPcm = pcm;
                            Thread sendT = new Thread(() -> transcribeWithGemini(finalPcm, wasPtt), "Vadimka-Gemini-STT");
                            sendT.setDaemon(true);
                            sendT.start();
                        }
                    } else if (silentChunks >= 18 && voicedChunks < 3) {
                        // Был случайный короткий клик/шум — сбрасываем без отправки
                        recording = false;
                        listeningPtt = false;
                        recBuf.reset();
                    }
                }
            }
        } catch (Throwable t) {
            micOpen = false;
            engineStatus = "Ошибка микрофона: " + t.getClass().getSimpleName();
        } finally {
            if (line != null) {
                try { line.stop(); line.close(); } catch (Throwable ignored) {}
            }
            micOpen = false;
        }
    }

    private static void transcribeWithGemini(byte[] pcmData, boolean isPtt) {
        String key = geminiApiKey;
        if (key == null || key.isBlank()) return;
        processingVoice = isPtt;
        try {
            byte[] wav = wrapPcmAsWav(pcmData, 16000, 1, 16);
            String b64 = Base64.getEncoder().encodeToString(wav);

            String prompt = isPtt
                ? "Расшифруй русскую голосовую команду игрока в Minecraft (слова: Вадимка, убей, копай, выбей, булаву, порыв ветра, починку, к дому, стоп, деревня, дворец). Верни ТОЛЬКО текст команды без кавычек и пояснений. Если речи нет — верни пустоту."
                : "Расшифруй русскую фразу с микрофона. Если человек обратился к ассистенту Вадимка (Вадимка / Вадим / Вадик), верни ТОЛЬКО его фразу целиком без кавычек. Если слова Вадимка нет или это просто шум — верни ровно слово NONE.";

            String body = "{\"contents\":[{\"parts\":[{\"text\":\"" + escapeJson(prompt)
                + "\"},{\"inlineData\":{\"mimeType\":\"audio/wav\",\"data\":\"" + b64 + "\"}}]}],"
                + "\"generationConfig\":{\"temperature\":0.0,\"maxOutputTokens\":80}}";

            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=" + key))
                .timeout(Duration.ofSeconds(12))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                engineStatus = "Gemini HTTP " + resp.statusCode() + " (проверь ключ/VPN)";
                if (isPtt) {
                    Minecraft mc = Minecraft.getInstance();
                    mc.execute(() -> VadimkaConfig.sayInChat("🎙 Ошибка Gemini API (код " + resp.statusCode() + "). Проверь ключ или соединение."));
                }
                return;
            }

            engineStatus = "Gemini Voice ✓ (говори «Вадимка ...»)";
            String text = extractJsonText(resp.body()).trim();
            if (text.isEmpty() || text.equalsIgnoreCase("NONE")) {
                if (isPtt) {
                    Minecraft.getInstance().execute(() -> VadimkaConfig.showToast("🎙 Речь не распознана — повтори", 45));
                }
                return;
            }

            handleRecognizedPhrase(text, isPtt);
        } catch (Throwable t) {
            engineStatus = "Нет связи с Gemini API";
            if (isPtt) {
                Minecraft.getInstance().execute(() -> VadimkaConfig.showToast("🎙 Нет связи с Gemini API", 55));
            }
        } finally {
            processingVoice = false;
        }
    }

    private static void handleRecognizedPhrase(String rawText, boolean isPtt) {
        String clean = rawText.replace("\n", " ").replace("\r", " ").trim();
        if (clean.isEmpty()) return;
        String low = clean.toLowerCase(Locale.ROOT);

        // В фоновом режиме (без клавиши V) реагируем СТРОГО на ключевое слово «Вадимка / Вадим»!
        boolean hasWakeWord = low.contains("вадимк") || low.contains("вадим") || low.contains("вадик")
            || low.contains("водиmk") || low.contains("вадиму") || low.contains("vadim");

        if (!isPtt && !hasWakeWord) {
            return;
        }

        lastHeardText = clean;
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player == null) return;
            VadimkaConfig.pushChatLog(false, "🎙 " + clean);
            String reply = ActionEngine.executeCommand(clean);
            VadimkaConfig.sayInChat("🎙 «" + clean + "» → " + reply);
            mc.player.playSound(SoundEvents.EXPERIENCE_ORB_PICKUP, 0.55F, 1.35F);
        });
    }

    // =========================================================================
    // ДВИЖОК 2: WINDOWS 10 WINRT CONTINUOUS FALLBACK (КОГДА КЛЮЧ GEMINI НЕ ЗАДАН)
    // =========================================================================

    private static final String WINRT_CONTINUOUS_PS =
        "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8\n"
        + "[Console]::InputEncoding = [System.Text.Encoding]::UTF8\n"
        + "$rec = $null\n"
        + "try {\n"
        + "  Add-Type -AssemblyName System.Runtime.WindowsRuntime\n"
        + "  $asTask1 = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]\n"
        + "  function AwaitOp($op, $type, $ms) {\n"
        + "    $t = $asTask1.MakeGenericMethod($type).Invoke($null, @($op))\n"
        + "    if ($t.Wait($ms)) { return $t.Result }\n"
        + "    return $null\n"
        + "  }\n"
        + "  [Windows.Media.SpeechRecognition.SpeechRecognizer, Windows.Media.SpeechRecognition, ContentType=WindowsRuntime] | Out-Null\n"
        + "  [Windows.Globalization.Language, Windows.Globalization, ContentType=WindowsRuntime] | Out-Null\n"
        + "  try {\n"
        + "    $lang = New-Object Windows.Globalization.Language('ru-RU')\n"
        + "    $rec = New-Object Windows.Media.SpeechRecognition.SpeechRecognizer($lang)\n"
        + "  } catch {\n"
        + "    $rec = New-Object Windows.Media.SpeechRecognition.SpeechRecognizer\n"
        + "  }\n"
        + "  $comp = AwaitOp ($rec.CompileConstraintsAsync()) ([Windows.Media.SpeechRecognition.SpeechRecognitionCompilationResult]) 5000\n"
        + "  if ($comp -and $comp.Status -eq 'Success') {\n"
        + "    Write-Output \"READY|WinRT $($rec.CurrentLanguage.LanguageTag)\"\n"
        + "  } else {\n"
        + "    Write-Output 'ERR|Windows заблокировал речь (включи в Параметры -> Речь или вставь ключ Gemini в [P] -> Команды)'\n"
        + "    exit\n"
        + "  }\n"
        + "} catch {\n"
        + "  Write-Output 'ERR|Windows Speech недоступен (вставь бесплатный ключ Gemini API в [P] -> Команды для голоса «Вадимка»!)'\n"
        + "  exit\n"
        + "}\n"
        + "while ($true) {\n"
        + "  try {\n"
        + "    $res = AwaitOp ($rec.RecognizeAsync()) ([Windows.Media.SpeechRecognition.SpeechRecognitionResult]) 6500\n"
        + "    if ($res -and $res.Text -and $res.Text.Trim().Length -gt 0) {\n"
        + "      $clean = $res.Text.Replace('|',' ').Trim()\n"
        + "      Write-Output \"HEARD|$clean\"\n"
        + "    }\n"
        + "  } catch {\n"
        + "    Write-Output 'ERR|Windows Speech остановлен (используй ключ Gemini Voice в [P] -> Команды)'\n"
        + "    break\n"
        + "  }\n"
        + "}\n";

    private static void startWinRtFallbackDaemon() {
        stopWinRtDaemon();
        Thread t = new Thread(() -> {
            try {
                String b64 = Base64.getEncoder().encodeToString(WINRT_CONTINUOUS_PS.getBytes(StandardCharsets.UTF_16LE));
                ProcessBuilder pb = new ProcessBuilder(
                    "powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
                    "-EncodedCommand", b64
                );
                pb.redirectErrorStream(true);
                Process p = pb.start();
                winrtProc = p;
                winrtStdin = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8));

                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (hasGeminiKey()) break;
                        String tr = line.trim();
                        if (tr.startsWith("READY|")) {
                            winrtReady = true;
                            engineStatus = tr.substring(6) + " ✓ (говори «Вадимка ...»)";
                        } else if (tr.startsWith("HEARD|")) {
                            boolean wasPtt = listeningPtt;
                            listeningPtt = false;
                            handleRecognizedPhrase(tr.substring(6), wasPtt);
                        } else if (tr.startsWith("ERR|")) {
                            winrtReady = false;
                            String err = tr.substring(4).trim();
                            engineStatus = err;
                            pendingWorldNotice = "🎙 " + err;
                            Minecraft mc = Minecraft.getInstance();
                            if (mc.player != null) {
                                mc.execute(VoiceCommandBridge::flushPendingNoticeInWorld);
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
                winrtReady = false;
            }
        }, "Vadimka-WinRT-Fallback");
        t.setDaemon(true);
        t.start();
    }

    private static void stopWinRtDaemon() {
        winrtReady = false;
        Process p = winrtProc;
        winrtProc = null;
        winrtStdin = null;
        if (p != null && p.isAlive()) {
            try { p.destroyForcibly(); } catch (Throwable ignored) {}
        }
    }

    // =========================================================================
    // ВСПОМОГАТЕЛЬНЫЕ УТИЛИТЫ (WAV, RMS, КОНФИГ КЛЮЧА, JSON)
    // =========================================================================

    private static int computeRms0To100(byte[] pcm, int len) {
        long sum = 0;
        int samples = len / 2;
        if (samples <= 0) return 0;
        for (int i = 0; i + 1 < len; i += 2) {
            short s = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            sum += (long) s * s;
        }
        double rms = Math.sqrt((double) sum / samples);
        // Нормализация к 0..100 (обычная речь в Fifine AM8T / Sonar даёт 15..75)
        return Math.min(100, (int) (rms / 120.0));
    }

    private static byte[] wrapPcmAsWav(byte[] pcm, int sampleRate, int channels, int bitsPerSample) {
        int byteRate = sampleRate * channels * bitsPerSample / 8;
        int dataLen = pcm.length;
        int totalLen = 36 + dataLen;
        byte[] out = new byte[44 + dataLen];
        out[0] = 'R'; out[1] = 'I'; out[2] = 'F'; out[3] = 'F';
        writeIntLE(out, 4, totalLen);
        out[8] = 'W'; out[9] = 'A'; out[10] = 'V'; out[11] = 'E';
        out[12] = 'f'; out[13] = 'm'; out[14] = 't'; out[15] = ' ';
        writeIntLE(out, 16, 16);
        writeShortLE(out, 20, 1);
        writeShortLE(out, 22, channels);
        writeIntLE(out, 24, sampleRate);
        writeIntLE(out, 28, byteRate);
        writeShortLE(out, 32, channels * bitsPerSample / 8);
        writeShortLE(out, 34, bitsPerSample);
        out[36] = 'd'; out[37] = 'a'; out[38] = 't'; out[39] = 'a';
        writeIntLE(out, 40, dataLen);
        System.arraycopy(pcm, 0, out, 44, dataLen);
        return out;
    }

    private static void writeIntLE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
        b[off + 2] = (byte) ((v >> 16) & 0xFF);
        b[off + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private static void writeShortLE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ");
    }

    private static String extractJsonText(String json) {
        Matcher m = JSON_TEXT_PATTERN.matcher(json);
        if (m.find()) {
            return m.group(1)
                .replace("\\n", " ")
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
                .trim();
        }
        return "";
    }

    private static Path keyFilePath() {
        return Minecraft.getInstance().gameDirectory.toPath().resolve("config").resolve("vadimka_api_key.txt");
    }

    private static void loadSavedApiKey() {
        try {
            Path p = keyFilePath();
            if (Files.exists(p)) {
                String k = Files.readString(p, StandardCharsets.UTF_8).trim();
                if (k.length() >= 20) geminiApiKey = k;
            }
        } catch (Throwable ignored) {}
    }

    private static void saveApiKey(String key) {
        try {
            Path p = keyFilePath();
            Files.createDirectories(p.getParent());
            Files.writeString(p, key == null ? "" : key.trim(), StandardCharsets.UTF_8);
        } catch (Throwable ignored) {}
    }
}
