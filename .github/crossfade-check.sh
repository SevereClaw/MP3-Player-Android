#!/usr/bin/env bash
# Плавный переход на эмуляторе: сколько плееров звучит одновременно, что показывает сессия, пауза посреди перехода.
set -u
PKG=com.severeclaw.mp3player
python3 - <<'PY'
import array, math, wave
for i, hz in enumerate((330, 440, 550, 660)):
    w = wave.open(f"!{i} - Fade{i}.wav", "wb")
    w.setparams((1, 2, 44100, 0, "NONE", ""))
    w.writeframes(array.array("h", (int(6000 * math.sin(2 * math.pi * hz * n / 44100)) for n in range(44100 * 20))).tobytes())
    w.close()
PY
adb shell pm clear $PKG >/dev/null            # забыть прежнюю очередь — тогда в очереди будет вся музыка
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS
adb shell pm grant $PKG android.permission.READ_MEDIA_AUDIO
adb shell mkdir -p /sdcard/Music/MP3PlayerTest
for f in \!*Fade*.wav; do adb push "$f" /sdcard/Music/MP3PlayerTest/ >/dev/null; done
adb shell content call --uri content://media --method scan_volume --arg external_primary >/dev/null
sleep 3
adb logcat -c

started() { adb shell dumpsys audio | grep "AudioPlaybackConfiguration" | grep "usage=USAGE_MEDIA" | grep -c "state:started"; }
session() { adb shell dumpsys media_session | grep -A12 "package=$PKG" | grep -E "state=PlaybackState|description=" | tr -s ' ' | sed -E 's/, buffered.*//' | tr '\n' ' '; }
gains() { adb shell dumpsys media.audio_flinger | grep -E "^ +[A-Z]? *[0-9]+ +yes" | tr -s ' ' | cut -c1-150 | tr '\n' '|'; }
MAX=0
watch() { end=$((SECONDS + $1)); while [ $SECONDS -lt $end ]; do n=$(started); [ "$n" -gt "$MAX" ] && MAX=$n; echo "FADE $(date +%S.%N | cut -c1-5) started=$n $(session) $(gains)"; sleep 0.3; done; }

adb shell am start -n $PKG/.MainActivity >/dev/null
sleep 8
adb shell cmd media_session dispatch play
echo "== сам переход"; watch 24
echo "== пауза посреди следующего перехода"
for _ in $(seq 100); do [ "$(started)" -ge 2 ] && break; sleep 0.2; done
sleep 1; echo "FADE before pause: started=$(started) $(session)"
adb shell cmd media_session dispatch pause; sleep 1
echo "FADE after pause: started=$(started) $(session)"
adb shell cmd media_session dispatch play; sleep 1
echo "FADE after play: started=$(started) $(session) $(gains)"
adb shell cmd media_session dispatch next; sleep 1
echo "FADE after next: started=$(started) $(session)"
adb logcat -d | grep -E "AndroidRuntime|FATAL|ExoPlayerImpl|AudioFocus|MediaSessionStub" | tail -30
[ "$MAX" -ge 2 ] || { echo "Перехода не было: две песни ни разу не звучали вместе"; exit 1; }
