#!/bin/bash
# Сборка для Google Play одним кликом (двойной клик в Finder или: bash tools/build-play.command).
#   1) собирает AAB для Play и APK для установки на телефон напрямую — оба подписаны ключом загрузки
#      (~/.gradle/gradle.properties → canasta.upload.*, README → «Сборка для Google Play»);
#   2) пишет весь вывод в build/build-play.log — его читает и чат приложений;
#   3) показывает AAB в Finder.
# Сайт — адрес и ключ из ~/.gradle/gradle.properties (по умолчанию https://canastacerca.com/).
set -u
cd "$(dirname "$0")/.." || exit 1
JBR="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
[ -d "$JBR" ] && export JAVA_HOME="$JBR"
mkdir -p build
LOG="build/build-play.log"
AAB="app/build/outputs/bundle/release/app-release.aab"
APK="app/build/outputs/apk/release/app-release.apk"
VERSION=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts)
CODE=$(sed -n 's/.*versionCode = \([0-9]*\).*/\1/p' app/build.gradle.kts)
if [ -f app/google-services.json ]; then
  FB="Crashlytics: есть (app/google-services.json) — перед загрузкой в Play обновить анкету «Безопасность данных»"
else
  FB="Crashlytics: нет (app/google-services.json не найден) — Firebase в сборке нет"
fi
# Адрес сайта в release — из ~/.gradle/gradle.properties (canasta.baseUrl), иначе прод. Для Play нужен только прод:
# адрес из `npm run share` (trycloudflare) в сборке для тестеров — приложение у всех откроет чужой туннель (T9, 7.12)
PROPS="$HOME/.gradle/gradle.properties"
SITE=$(sed -n 's/^[[:space:]]*canasta\.baseUrl[[:space:]]*[=:][[:space:]]*//p' "$PROPS" 2>/dev/null | tail -n 1 | tr -d '[:space:]')
[ -n "$SITE" ] || SITE="https://canastacerca.com/"
if grep -Eq '^[[:space:]]*canasta\.accessKey[[:space:]]*[=:][[:space:]]*[^[:space:]]' "$PROPS" 2>/dev/null; then KEY="есть"; else KEY="нет"; fi
SITEMSG="Сайт: $SITE · ключ закрытого сайта: $KEY"
if [ "$SITE" != "https://canastacerca.com/" ]; then
  SITEMSG="$SITEMSG — ⚠ НЕ прод: для Google Play уберите строку canasta.baseUrl из $PROPS"
  echo "$SITEMSG"
  read -r -p "Всё равно собрать с этим адресом? (y — да, Enter — нет) " ans
  [ "$ans" = "y" ] || { echo "Остановлено: адрес сайта не прод"; read -r -p "Enter, чтобы закрыть окно"; exit 1; }
fi

{
  echo "Сборка $VERSION ($CODE) — $(date '+%Y-%m-%d %H:%M:%S')"
  echo "$FB"
  echo "$SITEMSG"
  ./gradlew bundleRelease assembleRelease --console=plain 2>&1
  echo "exit=$?"
} | tee "$LOG"

if grep -q '^exit=0$' "$LOG" && [ -f "$AAB" ]; then
  ls -la "$AAB" "$APK" | tee -a "$LOG"
  # Release-lint (lintVital) Gradle гоняет сам внутри bundleRelease: ошибка lint — это exit≠0 выше
  if grep -q 'lintVital' "$LOG"; then LINT="Release-lint: пройден (lintVital)"; else LINT="Release-lint: в логе не найден — проверить"; fi
  echo "$LINT" | tee -a "$LOG"
  open -R "$AAB"
  echo
  echo "✓ Готово: $VERSION ($CODE). AAB — в Play Console («Внутреннее тестирование» → новый выпуск),"
  echo "  APK ($APK) — можно поставить на телефон напрямую. Лог — $LOG"
  echo "  $FB"
  echo "  $SITEMSG"
  echo "  $LINT"
else
  echo
  echo "✗ Сборка не удалась — ошибка выше и в $LOG"
fi
read -r -p "Enter, чтобы закрыть окно"
