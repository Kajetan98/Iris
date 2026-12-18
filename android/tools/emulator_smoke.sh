#!/usr/bin/env bash
# Próba APK w emulatorze Androida (CI, przed wydaniem): start aplikacji i polecenie wpisane w polu rozmowy
# ("jakie mam przypomnienia" działa bez modelu, a przechodzi przez całą turę rozmowy). Kończy się błędem, gdy
# proces aplikacji padnie albo odpowiedź nie pojawi się na ekranie. Wymaga Android SDK ($ANDROID_HOME) i KVM.
# Każde polecenie ma limit czasu, a etapy trafiają do adnotacji (log przebiegu jest dostępny tylko w przeglądarce).
# Użycie: tools/emulator_smoke.sh plik.apk katalog_na_logi
set -Eeuo pipefail # -E: pułapka ERR działa też w funkcjach (adb, screen)

apk="$1"
out="${2:-smoke}"
mkdir -p "$out"
sdk="${ANDROID_HOME:?brak ANDROID_HOME}"
image="system-images;android-34;google_apis;x86_64"
pkg="pl.iris.app"
adb_bin="$sdk/platform-tools/adb"
emu_pid=""

adb() { timeout "${T:-60}" "$adb_bin" "$@"; } # adb bez limitu potrafi czekać bez końca na urządzenie offline

note() { echo "::notice title=emulator::$1 (${SECONDS} s)"; }

fail() {
  trap - ERR
  local t=$SECONDS
  T=30 adb logcat -d > "$out/logcat.txt" 2>/dev/null || true
  T=20 adb logcat -d -b crash > "$out/crash.log" 2>/dev/null || true
  T=20 adb shell ps -A > "$out/ps.txt" 2>/dev/null || true
  { echo "emulator: $( [ -n "$emu_pid" ] && kill -0 "$emu_pid" 2>/dev/null && echo działa || echo nie działa )"
    T=10 adb devices 2>&1 | tail -n +2; sudo -n dmesg 2>/dev/null | grep -iE "qemu|emulator|oom|killed|segfault" | tail -n 5
  } > "$out/host.txt" 2>&1 || true
  echo "$1"
  cat "$out/crash.log" 2>/dev/null || true
  msg=$( (echo "$1 (${t} s)"; cat "$out/alive.txt" "$out/host.txt" 2>/dev/null; grep -i iris "$out/ps.txt" 2>/dev/null | head -5
    head -c 1500 "$out/am_start.txt" 2>/dev/null; head -c 6000 "$out/crash.log" 2>/dev/null
    grep -E "$pkg|AndroidRuntime|ActivityManager: (Process|Killing|Start proc)|DEBUG|libc|lowmemorykiller" \
      "$out/logcat.txt" 2>/dev/null | tail -n 40
    tail -n 25 "$out/emulator.log" 2>/dev/null) |
    sed ':a;N;$!ba;s/%/%25/g;s/\r/%0D/g;s/\n/%0A/g')
  echo "::error title=emulator::$msg"
  [ -n "$emu_pid" ] && kill "$emu_pid" 2>/dev/null || true
  exit 1
}
trap 'rc=$?; fail "Wiersz $LINENO: \"$BASH_COMMAND\" zakończyło się kodem $rc (124: limit czasu)."' ERR

alive() { # proces aplikacji żyje i w buforze awarii nie ma wpisu o niej (bywają wpisy innych procesów systemu)
  local pid crash
  pid=$(T=20 adb shell pidof "$pkg" 2>/dev/null | tr -d '\r' || true)
  crash=$(T=20 adb logcat -d -b crash 2>/dev/null | grep -c "$pkg" || true)
  echo "pidof $pkg: '$pid', wpisy o aplikacji w buforze awarii: ${crash:-0} (${SECONDS} s)" >> "$out/alive.txt"
  [ -n "$pid" ] && [ "${crash:-0}" = "0" ]
}

screen() { # hierarchia widoku (dostępność) do pliku
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null || fail "Nie udało się odczytać ekranu ($1)."
  adb shell cat /sdcard/ui.xml > "$out/$1.xml"
}

# Licencje przyjmuje wcześniejszy krok CI; `yes` w potoku kończy się sygnałem SIGPIPE, więc bez pipefail.
set +o pipefail
yes 2> /dev/null | timeout 900 "$sdk/cmdline-tools/latest/bin/sdkmanager" --install emulator platform-tools "$image" \
  > "$out/sdkmanager.log" 2>&1
set -o pipefail
[ -x "$sdk/emulator/emulator" ] || fail "sdkmanager nie zainstalował emulatora."
[ -d "$sdk/system-images/android-34/google_apis/x86_64" ] || fail "sdkmanager nie pobrał obrazu $image."
accel=$("$sdk/emulator/emulator" -accel-check 2>&1 | tr '\n' ' ' | tail -c 300 || true)
note "SDK gotowe. Przyspieszenie: $accel"

# avdmanager i emulator szukają urządzeń w różnych katalogach domowych; wspólny katalog usuwa rozbieżność.
export ANDROID_AVD_HOME="$out/avd"
mkdir -p "$ANDROID_AVD_HOME"
echo no | timeout 120 "$sdk/cmdline-tools/latest/bin/avdmanager" create avd --force -n smoke -k "$image" > /dev/null
"$sdk/emulator/emulator" -avd smoke -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect \
  -camera-back none -camera-front none < /dev/null > "$out/emulator.log" 2>&1 &
emu_pid=$!

booted=""
for _ in $(seq 1 120); do
  kill -0 "$emu_pid" 2>/dev/null || fail "Proces emulatora zakończył się przed startem systemu."
  if [ "$(T=10 adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then booted=1; break; fi
  sleep 5
done
[ -n "$booted" ] || fail "Emulator nie wystartował w 10 minut."
note "System w emulatorze wystartował."
for s in window_animation_scale transition_animation_scale animator_duration_scale; do
  adb shell settings put global "$s" 0
done
adb shell input keyevent 82 # odblokowanie ekranu

# Próba kontrolna: aplikacja systemowa. Jeśli po niej adb przestaje odpowiadać, problem leży w emulatorze, nie w IRIS.
adb shell am start -W -a android.settings.SETTINGS > /dev/null 2>&1 || true
sleep 5
[ -n "$(T=20 adb shell pidof com.android.settings 2>/dev/null | tr -d '\r' || true)" ] ||
  fail "Emulator nie odpowiada po starcie aplikacji Ustawienia (próba kontrolna)."
adb shell input keyevent 3 # ekran główny
note "Próba kontrolna (Ustawienia) przeszła."

T=300 adb install -r "$apk" > /dev/null
adb logcat -c
adb logcat -b crash -c || true
note "APK zainstalowany."

# Kod wyjścia `am start` nie rozstrzyga (przy awarii w trakcie startu bywa 255): decyduje proces i bufor awarii.
adb shell am start -W -n "$pkg/.MainActivity" > "$out/am_start.txt" 2>&1 || true
sleep 10
alive || fail "Aplikacja zamknęła się po starcie."
note "Aplikacja działa po starcie."

# Pole "Albo napisz tutaj": środek jego obszaru z hierarchii widoku.
screen start
read -r x1 y1 x2 y2 <<< "$(grep -o '<node [^>]*class="android.widget.EditText"[^>]*>' "$out/start.xml" | head -1 |
  grep -o 'bounds="[^"]*"' | grep -o '[0-9]\+' | tr '\n' ' ' || true)"
[ -n "${y2:-}" ] || fail "Na ekranie rozmowy nie ma pola tekstowego."
adb shell input tap $(( (x1 + x2) / 2 )) $(( (y1 + y2) / 2 ))
sleep 1
adb shell input text "jakie%smam%sprzypomnienia"
adb shell input keyevent 66 # Enter wysyła (ImeAction.Send)
sleep 6
alive || fail "Aplikacja zamknęła się po poleceniu wpisanym w rozmowie."

screen reply
grep -q "Nie masz przypomnień" "$out/reply.xml" || fail "Brak odpowiedzi na polecenie \"jakie mam przypomnienia\"."
note "Aplikacja działa w emulatorze: start i polecenie bez modelu."
adb emu kill > /dev/null 2>&1 || true
