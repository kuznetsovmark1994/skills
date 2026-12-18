# AGENT.md · как собрать и довести Selective Proxy

Документ для агента, который получил эту папку. Что делает приложение — в [README.md](README.md).
Здесь порядок работы: окружение, ядро, свой сервер, профиль, сборка, установка, проверка.

## 1. Окружение

- JDK 17.
- Android SDK: platform `android-36`, build-tools `36.0.0`, platform-tools (adb).
  Через `sdkmanager "platforms;android-36" "build-tools;36.0.0" "platform-tools"`.
- Gradle ставить не нужно: в проекте wrapper (Gradle 8.14.3, AGP 8.13.2).
- Python 3.10+ для `prepare.py`.
- `local.properties` с `sdk.dir=/путь/к/android-sdk` (его пишет `prepare.py`).

## 2. Ядро Xray (libv2ray.aar)

Ядро — готовая библиотека [AndroidLibXrayLite](https://github.com/2dust/AndroidLibXrayLite), в git не лежит.
`prepare.py` скачивает закреплённую версию и сверяет sha256:

- версия `v26.10.31`, URL
  `https://github.com/2dust/AndroidLibXrayLite/releases/download/v26.10.31/libv2ray.aar`;
- SHA-256 `2efdf731b1ed624eb1cb0d5a4d0aa95c0672e89f9702226d1ba2dc90308630b6`.

Если берёшь другую версию, поменяй `CORE_URL` и `CORE_SHA256` в `prepare.py` и проверь сумму сам:
`sha256sum app/libs/libv2ray.aar`. После смены ядра прогони тесты и проверку конфига (раздел 7).

## 3. Свой сервер Xray (VLESS + REALITY по TCP 443)

Нужен VPS за границей с публичным IPv4 и открытым TCP 443.

1. Поставить Xray: `bash -c "$(curl -L https://github.com/XTLS/Xray-install/raw/main/install-release.sh)" @ install`.
2. Сгенерировать ключи: `xray uuid` (id клиента), `xray x25519` (приватный и публичный ключ REALITY),
   `openssl rand -hex 8` (shortId).
3. Выбрать «чужой» сайт для маскировки (`dest`/`serverNames`): крупный HTTPS-сайт с TLS 1.3 и HTTP/2,
   который не блокируется у вас.
4. Положить конфиг в `/usr/local/etc/xray/config.json`, `systemctl restart xray`, проверить
   `xray run -test -c /usr/local/etc/xray/config.json`.

Пример серверного конфига (всё в угловых скобках заменить):

```json
{
  "log": {"loglevel": "warning"},
  "inbounds": [{
    "listen": "0.0.0.0", "port": 443, "protocol": "vless",
    "settings": {
      "clients": [{"id": "<UUID>", "flow": "xtls-rprx-vision"}],
      "decryption": "none"
    },
    "streamSettings": {
      "network": "raw", "security": "reality",
      "realitySettings": {
        "dest": "www.example.com:443",
        "serverNames": ["www.example.com"],
        "privateKey": "<REALITY_PRIVATE_KEY>",
        "shortIds": ["<SHORT_ID>"]
      }
    },
    "sniffing": {"enabled": true, "destOverride": ["http", "tls", "quic"]}
  }],
  "outbounds": [{"protocol": "freedom", "tag": "direct"}]
}
```

Запасной UDP-выход (если оператор режет долгие TCP-сессии): второй inbound VLESS поверх mKCP на UDP.
Параметры `kcpSettings` на сервере и в `servers.json` должны совпадать один в один (см. `own_udp` в
`servers.example.json`). Hysteria 2 тоже поддерживается как UDP-выход.

## 4. Профиль клиента и список выходов

Всё с доступами кладётся в `app/src/private/assets/`. Эта папка в `.gitignore`, в git её не коммитить.

- **Один сервер.** Собери клиентский JSON Xray с одним outbound VLESS (REALITY или TLS, network `raw`/`tcp`)
  и запусти `python3 prepare.py --profile /путь/client-profile.json --sdk /путь/android-sdk`.
  Скрипт скачает ядро, проверит sha256 и положит `client.json` с правами 600.
- **Несколько выходов.** Скопируй `servers.example.json` в `app/src/private/assets/servers.json`
  и заполни. Поля: `tag` (`[a-z0-9_]`, до 16 символов), `label` (подпись на экране), `remote`
  (`адрес:порт` входа), `transport` (`tcp`/`udp`), `outbound` (outbound Xray), `lte` (ранг выхода
  с входом на «белом» адресе, 1 — первый), `fallback: true` (свой запасной сервер, идёт последним).
  Порядок в файле — приоритет. Если есть `servers.json`, `client.json` не обязателен.
- **Коллектор журнала (необязательно).** `diag.example.json` → `app/src/private/assets/diag.json`
  с `url` и `token` своего сервера. Без него журнал остаётся на телефоне, а проверка 256 КБ, удалённый
  список выходов и закрепление выхода выключены.
- **Список приложений.** `RoutingPolicy.PACKAGES`, блок `<queries>` в `AndroidManifest.xml` и строка
  `apps` в `strings.xml` — правь все три места вместе.

## 5. Сборка и подпись

```bash
./gradlew --no-daemon :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

Release-сборка остановится, если нет `app/libs/libv2ray.aar` или нет ни `client.json`, ни `servers.json`.
На выходе неподписанные APK по ABI в `app/build/outputs/apk/release/` (arm64-v8a — телефон, x86_64 — эмулятор).

Подпись своим ключом (keystore хранить вне репозитория, все обновления подписывать им же):

```bash
keytool -genkeypair -v -keystore ~/keys/proxy.jks -alias proxy -keyalg RSA -keysize 4096 -validity 10000
BT=$ANDROID_HOME/build-tools/36.0.0
$BT/zipalign -p -f 16 app-arm64-v8a-release-unsigned.apk aligned.apk
$BT/apksigner sign --ks ~/keys/proxy.jks --ks-key-alias proxy --out selective-proxy.apk aligned.apk
$BT/apksigner verify --print-certs selective-proxy.apk
```

Выравнивание 16 КБ (`-p ... 16`) нужно для нативных библиотек на новых Android.

## 6. Установка на телефон

1. На телефоне включить «Для разработчиков» → «Отладка по USB».
2. `adb install -r selective-proxy.apk`.
3. Открыть приложение, нажать кнопку, разрешить VPN и уведомления. Один раз приложение попросит
   снять ограничение батареи: согласиться, иначе Samsung и другие усыпляют фон.
4. Постоянный VPN включается в системных настройках VPN («Постоянная VPN»).

## 7. Проверка

- Тесты: `./gradlew :app:testDebugUnitTest`. Скриншоты экрана: `-Pscreenshots=/папка`.
- Конфиг ядра: снять сгенерированный конфиг и проверить его настольным Xray той же версии
  (`xray run -test -c config.json`).
- Какие приложения в туннеле: `adb shell dumpsys connectivity | grep -A3 "VPN"` и
  `adb shell dumpsys vpn_management` (или `dumpsys connectivity` → `UIDs`). В туннеле должны быть
  только приложения из списка.
- IP: в браузере (он вне туннеля) открыть сервис «мой IP» — должен быть адрес оператора. Через
  Telegram или YouTube открыть ту же ссылку во встроенном браузере — адрес вашего сервера.
- Журнал: `adb shell run-as org.example.proxy cat files/diag/journal.jsonl | tail` (только debug-сборка)
  либо через коллектор. Ключевые события: `switch`, `health`, `probe`, `whitelist`, `pool`.

## Подводные камни

- **Android Auto, «Communication error 21».** Беспроводной Android Auto ругается на VPN, который
  заворачивает весь телефон или сервисы Google. Здесь в туннеле только приложения из списка,
  а Android Auto, Google Play Services и сеть машины остаются снаружи. Не добавляй в список пакеты
  Google (`com.google.android.gms`, `com.google.android.projection.gearhead`). Локальные сети, включая
  Wi-Fi Direct 192.168.49.0/24, исключены из маршрутов. Проверять в реальной машине: сборка и тесты этого
  не доказывают.
- **«Блокировать соединения без VPN» включать нельзя.** Тогда Android оставит без интернета все
  приложения вне списка, включая Android Auto. Приложение показывает предупреждение, если опция включена.
- **Белые списки на LTE.** Некоторые операторы при ограничениях пускают только на «свои» адреса.
  Сотовая сеть становится непроверенной, обычные выходы не отвечают. Нужен хотя бы один выход с входом
  на разрешённом адресе (поле `lte`), иначе на мобильной сети прокси будет ждать интернет.
- **Глушение долгих TCP-сессий.** Встречается, что оператор режет REALITY к адресам крупных облаков через
  десятки секунд. Помогают выходы у других хостеров, SNI крупных CDN и запасной UDP-выход (mKCP или
  Hysteria 2).
- **Xray 26.10+ не пускает VLESS без TLS на внешний адрес.** Поэтому mKCP-выход (без TLS) ходит через
  петлевое `UdpRelay`: ядро видит 127.0.0.1, реле отправляет пакеты на сервер. Не меняй это на прямое
  подключение.
- **IPv6 на мобильной сети.** Телефон почти всегда получает IPv6, а у части выходов его нет. TUN
  передаёт выходу имя сайта (sniffing), чтобы адрес резолвил сам выход. Не выключай sniffing в `CoreConfig`.
- **Чужой VPN занял слот.** Если включить другой VPN, система отзывает разрешение. Приложение
  останавливается и просит разрешение заново одним нажатием.
- Не логировать профиль: UUID, ключи и текст исключений ядра в журнал не пишутся. Сохраняй это правило.

## Что доделать после вырезания

Из исходного проекта убраны виджет часов, будильник, самообновление и серверные скрипты коллектора.
Код ниже собран без них, но эти места проверь и доведи:

1. **Проверка на телефоне.** После вырезания проект собирается: 80 unit-тестов зелёные, `lintRelease`
   без ошибок, `assembleRelease` с `servers.example.json` даёт оба APK. На реальном телефоне и в машине
   эта версия не проверялась.
2. **Коллектор журнала.** Серверная часть не входит в проект. Протокол, который ждёт приложение
   (заголовок `X-Token`): `POST {url}/log` — gzip NDJSON пачки журнала; `GET {url}/config` —
   `{"pin": "<tag или пусто>", "probeSec": 60, "bulk": true}`; `GET {url}/blob?n=<байт>` — n любых байт
   для проверки скорости; `GET {url}/exits?v=<версия>` — `{"version": "...", "exits": [...]}` или 304.
   Нужен — напиши маленький сервер. Не нужен — оставь `diag.json` пустым.
3. **Возврат с запасного выхода без коллектора.** Без `diag.json` проверки 256 КБ нет, и `ServerChoice`
   не возвращает трафик с запасного выхода на основной. Если коллектора не будет, перенеси проверку
   на публичный файл (например, CDN) в `Journal.blobHost()/blobPath()`.
4. **Список приложений в одном месте.** Сейчас он в трёх местах (см. раздел 4). Можно сделать экран
   выбора приложений.
5. **Иконка и название.** Иконка — простой знак питания. Название `Selective Proxy` в `strings.xml`,
   `applicationId org.example.proxy` в `app/build.gradle` — поменяй на свой пакет.
6. **Шрифты экрана** заменены системными `sans-serif-*`; при желании верни свои.
7. **Телеметрия Telegram.** `DiagService.TELEGRAM_DC` — публичный адрес дата-центра Telegram для замера
   прямой доступности. Не нужен — удали замер.
8. **`Journal.relayEndpoint()`** остался от старого режима обхода и нигде не используется — можно удалить.
9. **Строки интерфейса** только на русском. Для других языков добавь `values-en/strings.xml`.
