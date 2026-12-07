package ru.vadimka.assistant.client;

import net.minecraft.client.Minecraft;
import net.minecraft.sounds.SoundEvents;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;

/**
 * Голосовые команды Вадимки на Windows 10 (клавиша V — Push/Toggle-to-Talk, не мешает Discord!):
 * - Держит ОДИН тихий фоновый процесс WinRT SpeechRecognizer (ru-RU, встроен в Windows 10).
 * - Пока клавишу V не нажали — микрофон выключен, нагрузка на CPU = 0%.
 * - При нажатии V слушает фразу («убей 3 зомби», «копай лестницей», «выбей булаву», «к дому», «стоп»)
 *   и сразу выполняет её через ActionEngine на клиентском потоке Minecraft!
 */
public final class VoiceCommandBridge {
    private VoiceCommandBridge() {}

    private static volatile boolean daemonStarted = false;
    private static volatile boolean ready = false;
    private static volatile boolean listening = false;
    private static volatile String engineStatus = "Готов (нажми V)";
    private static volatile String lastHeardText = "";

    private static volatile Process proc = null;
    private static volatile BufferedWriter stdin = null;
    private static final Object WRITE_LOCK = new Object();

    public static boolean isReady() { return ready; }
    public static boolean isListening() { return listening; }
    public static String getEngineStatus() { return engineStatus; }
    public static String getLastHeardText() { return lastHeardText; }

    private static final String VOICE_DAEMON_PS =
        "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8\n"
        + "[Console]::InputEncoding = [System.Text.Encoding]::UTF8\n"
        + "$rec = $null\n"
        + "$mode = 'NONE'\n"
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
        + "    $mode = 'WINRT'\n"
        + "    Write-Output \"READY|WinRT ($($rec.CurrentLanguage.LanguageTag))\"\n"
        + "  } else {\n"
        + "    $st = if ($comp) { $comp.Status.ToString() } else { 'CompileTimeout' }\n"
        + "    Write-Output \"ERR|Включи в Windows: Параметры -> Конфиденциальность -> Речь ($st)\"\n"
        + "  }\n"
        + "} catch {\n"
        + "  $msg = $_.Exception.Message\n"
        + "  if ($msg -match '0x80045509' -or $msg -match 'privacy' -or $msg -match 'speech') {\n"
        + "    Write-Output 'ERR|Включи в Windows: Параметры -> Конфиденциальность -> Речь'\n"
        + "  } else {\n"
        + "    Write-Output \"ERR|Микрофон/Речь Windows недоступны ($msg)\"\n"
        + "  }\n"
        + "}\n"
        + "while ($true) {\n"
        + "  $cmd = [Console]::In.ReadLine()\n"
        + "  if ($null -eq $cmd) { break }\n"
        + "  $c = $cmd.Trim().ToUpper()\n"
        + "  if ($c -eq 'LISTEN') {\n"
        + "    if ($mode -ne 'WINRT' -or -not $rec) {\n"
        + "      Write-Output 'ERR|Включи в Windows: Параметры -> Конфиденциальность -> Речь'\n"
        + "      continue\n"
        + "    }\n"
        + "    Write-Output 'LISTENING|1'\n"
        + "    try {\n"
        + "      $res = AwaitOp ($rec.RecognizeAsync()) ([Windows.Media.SpeechRecognition.SpeechRecognitionResult]) 7000\n"
        + "      if ($res -and $res.Text -and $res.Text.Trim().Length -gt 0) {\n"
        + "        $clean = $res.Text.Replace('|',' ').Trim()\n"
        + "        Write-Output \"HEARD|$clean\"\n"
        + "      } else {\n"
        + "        Write-Output 'TIMEOUT|Тишина'\n"
        + "      }\n"
        + "    } catch {\n"
        + "      $em = $_.Exception.Message\n"
        + "      if ($em -match '0x80045509') {\n"
        + "        Write-Output 'ERR|Включи в Windows: Параметры -> Конфиденциальность -> Речь'\n"
        + "      } else {\n"
        + "        Write-Output \"ERR|Ошибка записи речи\"\n"
        + "      }\n"
        + "    }\n"
        + "  }\n"
        + "}\n";

    public static void ensureStarted() {
        if (daemonStarted) return;
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            engineStatus = "Только Windows 10/11";
            return;
        }
        daemonStarted = true;
        engineStatus = "Подключаю микрофон...";

        Thread t = new Thread(() -> {
            try {
                String b64 = Base64.getEncoder().encodeToString(VOICE_DAEMON_PS.getBytes(StandardCharsets.UTF_16LE));
                ProcessBuilder pb = new ProcessBuilder(
                    "powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
                    "-EncodedCommand", b64
                );
                pb.redirectErrorStream(true);
                Process p = pb.start();
                proc = p;
                stdin = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8));

                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        handleDaemonLine(line.trim());
                    }
                }
            } catch (Throwable ignored) {
                engineStatus = "Ошибка запуска речи";
            } finally {
                ready = false;
                listening = false;
                daemonStarted = false;
            }
        }, "Vadimka-Voice-Daemon");
        t.setDaemon(true);
        t.start();
    }

    public static void triggerListen() {
        if (!VadimkaConfig.voiceCommandsEnabled) {
            VadimkaConfig.showToast("Голосовые команды выкл (включи в [P] -> Команды)", 65);
            return;
        }
        ensureStarted();
        if (listening) {
            listening = false;
            VadimkaConfig.showToast("🎙 Прослушивание отменено", 40);
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 0.45F, 1.4F);
        }
        synchronized (WRITE_LOCK) {
            try {
                if (stdin != null && proc != null && proc.isAlive()) {
                    listening = true;
                    stdin.write("LISTEN");
                    stdin.newLine();
                    stdin.flush();
                } else {
                    VadimkaConfig.showToast("🎙 " + engineStatus, 70);
                }
            } catch (Throwable ignored) {
                listening = false;
            }
        }
    }

    private static void handleDaemonLine(String line) {
        Minecraft mc = Minecraft.getInstance();
        if (line.startsWith("READY|")) {
            ready = true;
            engineStatus = "Готов (" + line.substring(6) + ")";
        } else if (line.startsWith("LISTENING|")) {
            listening = true;
        } else if (line.startsWith("HEARD|")) {
            listening = false;
            String heard = line.substring(6).trim();
            lastHeardText = heard;
            if (!heard.isEmpty()) {
                mc.execute(() -> {
                    if (mc.player == null) return;
                    VadimkaConfig.pushChatLog(false, "🎙 " + heard);
                    String reply = ActionEngine.executeCommand(heard);
                    VadimkaConfig.sayInChat("🎙 «" + heard + "» → " + reply);
                    mc.player.playSound(SoundEvents.EXPERIENCE_ORB_PICKUP, 0.55F, 1.35F);
                });
            }
        } else if (line.startsWith("TIMEOUT|")) {
            listening = false;
            mc.execute(() -> VadimkaConfig.showToast("🎙 Не расслышал — нажми V и повтори", 50));
        } else if (line.startsWith("ERR|")) {
            listening = false;
            String err = line.substring(4).trim();
            engineStatus = err;
            mc.execute(() -> VadimkaConfig.sayInChat("🎙 " + err));
        }
    }
}
