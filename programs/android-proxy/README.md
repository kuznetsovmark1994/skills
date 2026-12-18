# Selective Proxy · Android

Выборочный VPN для Android. Через свой сервер Xray идут только выбранные приложения (по умолчанию
Telegram, YouTube, Instagram и ChatGPT). Все остальные ходят в интернет напрямую. Банковские
приложения, Android Auto, местные сервисы и сеть автомобиля VPN не видят и не ломаются.

Инструкция для агента, который собирает и доводит проект: [AGENT.md](AGENT.md).

## Зачем

Обычный VPN заворачивает весь телефон. Из-за этого банки и госсервисы видят зарубежный адрес,
беспроводной Android Auto пишет «Communication error 21», а местные сайты открываются медленнее.
Здесь туннель получают только приложения из списка. Если ни одно из них не установлено, запуск
останавливается с ошибкой: пустой список Android понял бы как «весь телефон».

## Как работает

- **VpnService с allowed-apps.** `ProxyVpnService` поднимает TUN только для пакетов из
  `RoutingPolicy.PACKAGES`. Локальные сети (домашний Wi-Fi, Wi-Fi Direct беспроводного Android Auto,
  link-local, multicast) исключены из маршрутов. На Android 13+ через `excludeRoute`, на старых версиях
  маршрутом «весь интернет минус локальные сети».
- **Ядро Xray.** Сетевой движок — готовая библиотека AndroidLibXrayLite (`libv2ray.aar`, ядро
  v2rayNG) со встроенным TUN. Конфиг ядра собирает `CoreConfig`: на каждый выход свой outbound и свой
  локальный SOCKS с паролем для проверок, TUN идёт в активный выход.
- **Реле.** Ядро всегда стучится на 127.0.0.1. Дальше `SocketRelay` (TCP) и `UdpRelay` (UDP) отправляют
  уже зашифрованные байты на сервер через выбранную физическую сеть. Так туннель переживает смену
  Wi-Fi ↔ LTE без «дыры»: TUN остаётся открытым, перезапускаются только ядро и реле.
- **Пул выходов.** Список выходов лежит в `servers.json` (пример — `servers.example.json`) или
  приходит с сервера-коллектора (`Catalog`). `Pinger` меряет TCP-пинг до каждого входа, `Pool` берёт
  лучшие: сначала обычные выходы, потом LTE-входы, в конце свои запасные серверы (`fallback`).
- **Проверки и переключение.** Раз в минуту (при сбое чаще) каждый выход проверяется через настоящий
  туннель: YouTube `generate_204`, при наличии коллектора ещё 256 КБ загрузки. `ServerChoice` решает,
  когда уходить с выхода: два проваленных круга подряд, либо один провал плюс сломанные живые
  соединения. Возврат с запасного выхода на основной идёт осторожно, с испытательным сроком.
- **Белые списки на мобильной сети.** Когда оператор пускает только на «свои» адреса, Android
  помечает сотовую сеть как непроверенную. `NetworkPolicy` это замечает, `Whitelist` переводит туннель
  на выходы с входом на разрешённом адресе (поле `lte` в `servers.json`).
- **Журнал.** `Journal` и `DiagService` всё время пишут локальный журнал `files/diag/journal.jsonl`:
  смены сети, состояния туннеля, соединения, строки лога Xray, замеры. Отправка журнала на свой
  сервер включается только файлом `diag.json` (пример — `diag.example.json`), по умолчанию её нет.
- **Автозапуск.** `BootReceiver` поднимает VPN после перезагрузки, если он был включён.

На экране одна кнопка «вкл/выкл», статус и подпись, через какой выход идёт трафик.

## Структура

```
android-proxy/
├── README.md, AGENT.md          документация
├── prepare.py                   скачивает ядро, проверяет sha256, кладёт client.json в private-ассеты
├── servers.example.json         пример списка выходов (плейсхолдеры)
├── diag.example.json            пример настройки коллектора журнала (по умолчанию выключен)
├── build.gradle, settings.gradle, gradle.properties, gradlew*, gradle/wrapper/
└── app/
    ├── build.gradle             applicationId org.example.proxy, сплиты arm64-v8a и x86_64
    ├── libs/                    сюда prepare.py кладёт libv2ray.aar (в git не идёт)
    └── src/
        ├── main/AndroidManifest.xml
        ├── main/assets/licenses/ лицензия AndroidLibXrayLite (LGPL-3.0)
        ├── main/java/org/example/proxy/
        │   ├── ProxyVpnService      VPN, сессии ядра, проверки, переключения
        │   ├── ConnectionController, TunnelSession   запуск/остановка/смена сети без гонок
        │   ├── CoreConfig           конфиг Xray
        │   ├── Servers, Catalog, Pool, Pinger        список выходов и пул
        │   ├── Probe, ServerChoice                    проверки и правило переключения
        │   ├── NetworkPolicy, Whitelist, RoutingPolicy   выбор сети, белые списки, маршруты и приложения
        │   ├── SocketRelay, UdpRelay                  петлевые реле
        │   ├── Journal, DiagService                   журнал и диагностика
        │   ├── MainActivity, BootReceiver
        ├── main/res/                экран, строки, иконка
        ├── private/assets/          client.json, servers.json, diag.json (в git не идут)
        └── test/java/org/example/proxy/   unit-тесты (JUnit + Robolectric)
```

## Лицензии

- [AndroidLibXrayLite, LGPL-3.0](https://github.com/2dust/AndroidLibXrayLite) — подключается
  неизменённой библиотекой с проверкой контрольной суммы, текст лицензии лежит в assets APK.
- [Xray-core, MPL-2.0](https://github.com/XTLS/Xray-core).
