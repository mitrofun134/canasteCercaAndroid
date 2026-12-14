#!/usr/bin/env bash
# Тест-кейсы QA P0/P1 с «Как» = UI или e2e — автотестами qa/e2e сайта, но внутри приложения на эмуляторе (T7).
# Внутри reactivecircus/android-emulator-runner. Перед этим (workflow): адрес 10.0.2.2 на lo машины CI и демо-сервер
# на 0.0.0.0:3000 — так http://10.0.2.2:3000 открывается и в приложении на эмуляторе, и у самих тестов.
#   CC_OUT, CC_WEB, CC_APK_DIR, CC_DENSITY, CC_NAME — как у tools/ci/emulator-run.sh
set -uo pipefail
OUT=${CC_OUT:?}
WEB=${CC_WEB:?}
APKS=${CC_APK_DIR:?}
HERE=$(cd "$(dirname "$0")" && pwd)
PKG=ar.canastacerca
mkdir -p "$OUT/video"

adb wait-for-device
# Окна «… isn't responding» на медленном эмуляторе забирают касания и «назад» у тестов — не показывать
adb shell settings put global hide_error_dialogs 1 >/dev/null 2>&1
if [ -n "${CC_DENSITY:-}" ]; then adb shell wm density "$CC_DENSITY"; fi
WV=$(adb shell dumpsys webviewupdate 2>/dev/null | tr -d '\r' | grep -m1 -i "current webview package" | sed 's/.*: *//')
echo "Android $(adb shell getprop ro.build.version.release | tr -d '\r'), WebView ${WV:-?}, экран $(adb shell wm size | tr -d '\r' | sed 's/.*: //')"
if ! adb install -r -g "$(find "$APKS" -name app-debug.apk | head -n 1)"; then
  echo "::error title=${CC_NAME:-QA в приложении}::приложение не установилось"
  exit 1
fi

adb logcat -c || true
adb logcat -v threadtime >"$OUT/logcat.txt" 2>&1 &
LOGCAT=$!
touch "$OUT/.rec"
(
  n=1
  while [ -f "$OUT/.rec" ]; do
    adb shell screenrecord --bit-rate 4000000 --time-limit 170 "/sdcard/Download/qa-rec-$n.mp4" >/dev/null 2>&1 || sleep 2
    n=$((n + 1))
  done
) &
REC=$!

PATTERN=$(CC_OUT="$OUT" node "$HERE/cases.js" "$WEB/qa/TEST-CASES.md" ui)
# Только файлы, где есть автотест с номером выбранного кейса: остальные node --test всё равно запускал бы целиком
# (14.12: 32 файла из 59). Часть прогона (CC_SHARD=2/4 — у каждой части свой эмулятор): файлы по кругу
FILES=$(cd "$WEB" && node -e '
const fs = require("fs"); const re = new RegExp(process.argv[1]);
const [i, n] = (process.env.CC_SHARD || "1/1").split("/").map(Number);
const all = fs.readdirSync("qa/e2e").filter((f) => f.endsWith(".test.js") && re.test(fs.readFileSync("qa/e2e/" + f, "utf8"))).sort();
process.stdout.write(all.filter((f, k) => k % n === i - 1).map((f) => "qa/e2e/" + f).join(" "));' "$PATTERN")
echo "Файлы автотестов QA${CC_SHARD:+ (часть $CC_SHARD)}: $(echo $FILES | wc -w)"
[ -n "$FILES" ] || FILES=qa/e2e/ui.test.js
(cd "$WEB" && npm i --no-save --no-audit --no-fund playwright >/dev/null 2>&1) || echo "::warning::npm i playwright не прошёл"

(
  cd "$WEB" &&
    CC_WEB="$WEB" QA_ANDROID=1 QA_ANDROID_PKG=$PKG QA_BASE=http://10.0.2.2:3000 \
      NODE_OPTIONS="--require=$HERE/android-preload.js" \
      timeout 960 node --test --test-concurrency=1 --test-timeout=600000 --test-name-pattern="$PATTERN" \
      --test-reporter=spec --test-reporter-destination=stdout \
      --test-reporter=junit --test-reporter-destination="$OUT/qa-ui.xml" \
      $FILES
) 2>&1 | tee "$OUT/qa-ui.txt"
code=${PIPESTATUS[0]}
# Кейсы без автотеста считаем только по всему прогону: у части — только её файлы. Оборвали — итог по выводу spec
CASES="$OUT/qa-cases-ui.txt"
[ -n "${CC_SHARD:-}" ] && CASES=""
node "$HERE/report.js" "$OUT/qa-ui.xml" "${CC_NAME:-QA в приложении}" "$CASES" "$OUT/qa-ui.txt"

rm -f "$OUT/.rec"
adb shell 'for p in $(pidof screenrecord); do kill -2 $p; done' >/dev/null 2>&1
sleep 3
kill "$REC" "$LOGCAT" >/dev/null 2>&1
for f in $(adb shell ls /sdcard/Download/ 2>/dev/null | tr -d '\r' | grep '^qa-rec-.*\.mp4$'); do
  adb pull "/sdcard/Download/$f" "$OUT/video/" >/dev/null 2>&1
done
[ "$code" = 124 ] && echo "::error title=${CC_NAME:-QA в приложении}::не уложились в 16 минут — прогон оборван"
exit "$code"
