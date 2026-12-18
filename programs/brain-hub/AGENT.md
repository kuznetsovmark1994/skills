# AGENT.md · как довести Brain Hub до рабочего состояния

Инструкция для ИИ-агента (Claude Code, Codex и т. п.), который ставит Brain Hub на машину пользователя. Делай шаги сам. От человека нужны только оплата сервера, пароль администратора (UAC или sudo) и разрешения macOS на микрофон и запись звука.

## 0. Что выяснить у человека одним сообщением

1. Mac или Windows, версия ОС.
2. Есть ли сервер за рубежом с root-доступом по SSH. Если нет, предложи арендовать VPS (Debian 12/13, 1 vCPU, 1 ГБ, статический IPv4). Лучше два у разных провайдеров: основной и запасной.
3. Какие приложения пускать через прокси. По умолчанию: Claude, ChatGPT/Codex, Chrome.
4. Нужна ли запись звука и куда отправлять куски: свой сервер (HTTP), сетевая папка, Syncthing или «пока только локально».
5. Есть ли рабочий VPN или корпоративный браузер, которые должны остаться напрямую.

## 1. Сервер Xray

```bash
scp server/setup-xray.sh root@SERVER:/root/
ssh root@SERVER 'bash /root/setup-xray.sh SERVER_IPV4'
```

Скрипт ставит Xray с официального релиза GitHub с закреплённой версией и проверкой SHA-256 (для новой версии обнови `version` и `sha256` в начале скрипта), создаёт VLESS + REALITY + Vision на TCP 443, пишет `/etc/xray/config.json` (серверный ключ) и `/etc/xray/client.json` (профиль клиента без приватного ключа). Unit — `server/xray.service`.

- Закрой SSH снаружи, оставь доступ только с адресов пользователя или через промежуточный сервер.
- Профиль клиента забирай `server/fetch-client.py` (переменные `XRAY_SERVER`, при необходимости `XRAY_SSH_JUMP`). Он проверяет ключ хоста и сохраняет файл с правами 0600.
- Ключи, UUID и профили никогда не коммить.

## 2. Windows

Требования: Windows 10/11 x64. Компилятор C# входит в .NET Framework 4.x (`csc.exe`), отдельный SDK не нужен. Для ProxyGuard нужны Visual Studio Build Tools с C++ и Windows SDK.

1. Положи `xray.exe` (официальный релиз, проверь SHA-256) рядом с `build\BrainHub.exe`.
2. Профиль клиента: `%LOCALAPPDATA%\BrainHub\config\client.json`. Нужны inbound HTTP `127.0.0.1:18080` (основной) и, если Chrome идёт отдельным выходом, `127.0.0.1:18081`. Только IPv4 loopback.
3. Настройки центра: `%LOCALAPPDATA%\BrainHub\hub-config.json`:
   ```json
   {
     "ProxyPort": 18080,
     "ProxyExitIp": "203.0.113.10",
     "FallbackProxyExitIps": [],
     "FallbackSshHost": "",
     "FallbackSocksPort": 0,
     "RecorderPath": "C:\\brain-hub\\recorder\\recorder.py",
     "PythonPath": "C:\\brain-hub\\venv\\Scripts\\pythonw.exe",
     "AudioStatusPath": "C:\\brain-hub\\logs\\status.json",
     "DoctorStatusPath": "",
     "StopFlagPath": "C:\\brain-hub\\stop.flag",
     "ManageRecorder": true
   }
   ```
   `ProxyExitIp` — публичный IP твоего сервера. Центр сверяет с ним фактический выход.
4. Сборка и установка: `.\Build.ps1`, затем `.\Install.ps1`. Install регистрирует задачу планировщика «при входе» и ярлык «Brain Hub». Это пользовательское приложение. Службой Windows оно не является.
5. Рекордер: Python 3.12, `python -m venv C:\brain-hub\venv`, `pip install numpy soxr pyaudiowpatch`, скопировать `windows\recorder\*` в `C:\brain-hub\recorder\`. Центр сам запускает и перезапускает рекордер. Куски падают в `C:\brain-hub\inbox`.
6. Доставка: Syncthing на `C:\brain-hub\inbox` или `uploader.py` задачей планировщика (`UPLOAD_URL` + `UPLOAD_TOKEN` или `UPLOAD_DIR`).
7. Claude Desktop: политика `HKCU\SOFTWARE\Policies\Claude`, строка `egressProxyUrl` = `http://127.0.0.1:18080`. Действует со следующего запуска Claude.
8. ProxyGuard (по желанию, требует UAC): `.\Build-ProxyGuard.ps1`, затем `.\Set-ProxyGuard.ps1 -Action Install`. Список защищаемых программ — массивы в начале `src\ProxyGuard.cpp`, правь под нужные приложения. Установщик сам проверяет Chrome в двух режимах и откатывает фильтры, если проверка не прошла за минуту. Откат: `-Action Remove`.

## 3. Mac

Требования: macOS 14.2+ (системный звук через Core Audio tap), Xcode Command Line Tools, Python 3.

1. Xray: бинарник в `~/Library/Application Support/Brain Hub/bin/xray`, профиль в `.../Brain Hub/Private/xray-exit.json` (права 0600). `macos/install.py` создаёт LaunchAgent `org.example.brainhub.xray`. `macos/app_proxy.py` разносит приложения по отдельным loopback-портам (Chrome `18081`, остальные `18083`).
2. Настройки: `~/Library/Application Support/Brain Hub/config.json`:
   ```json
   { "exitIP": "203.0.113.10", "ports": [18081, 18083], "uploadURL": "", "uploadToken": "", "uploadDir": "" }
   ```
3. Сборка: `macos/build.sh ~/Applications`. Затем `"Brain Hub.app/Contents/MacOS/Brain Hub" --enable-login` для автозапуска.
4. Разрешения: при первом включении записи macOS спросит микрофон и запись системного звука. Подпись ad-hoc меняется при каждой пересборке, и macOS может спросить снова. Для постоянной установки подпиши своим Developer ID.
5. Chrome через прокси: профиль `macos/Chrome-Xray.mobileconfig` (политика `ProxySettings`, `fixed_servers`, `http://127.0.0.1:18081`). Проверь QUIC и WebRTC.
6. Codex/ChatGPT: переменные `HTTPS_PROXY`/`HTTP_PROXY` на `http://127.0.0.1:18083` при запуске или их собственные настройки прокси.
7. Запасной путь: `macos/install_proxy_failover.py` ставит монитор `proxy_failover.py`. Он проверяет выход напрямую и через SSH-прыжок (`BRAINHUB_SSH_HOST`) и переключает новые соединения на рабочий путь.

## 4. Виртуальные машины для агентов

Удобная схема: агенты (Claude Code, Codex) живут в отдельной ВМ, хост держит прокси.

- Mac: UTM, сеть «Host Only» + «Shared». На хосте слушай приватный адрес host-only интерфейса (например `192.168.160.1:18082`) и пересылай на `127.0.0.1:18080`. Подойдёт маленький TCP-релей по образцу `server/relay.py` или inbound Xray на этом адресе. В гостевой ВМ пропиши `HTTPS_PROXY=http://192.168.160.1:18082`.
- Windows: Hyper-V или VMware, та же схема через внутренний коммутатор. Firewall открывай только для адреса гостя.
- Внутри ВМ прокси не храни: сломался выход — чинишь в одном месте на хосте.

## 5. Проверки перед сдачей

```bash
curl -fsS --proxy http://127.0.0.1:18080 https://www.cloudflare.com/cdn-cgi/trace   # ip= должен быть IP сервера
```

- Значок зелёный, после сна и смены Wi-Fi через минуту снова зелёный.
- Выключи Xray: значок красный, Windows показывает уведомление, защищённые программы (при ProxyGuard) теряют сеть и не уходят напрямую.
- Запись: через 2–3 минуты в `inbox` появляется WAV, слева голос, справа звук из колонок. Доставка забрала файл в `inbox/sent` или в Syncthing.
- Тишина в соединении 60 секунд не рвёт поток (см. подводные камни).

## 6. Подводные камни, на которые уже наступали

- **Обрыв через 10 секунд тишины.** Если между клиентом и сервером стоит самописный TCP-релей с `socket.create_connection(..., timeout=10)`, таймаут остаётся на сокете и рвёт любой молчащий поток. Симптом: «Model unavailable» и обрывы ответов моделей. В `server/relay.py` уже стоит `settimeout(None)` и TCP keepalive.
- **Мобильный интернет в России** часто душит соединение к крупным облакам (AWS и т. п.) сразу после рукопожатия. Держи второй выход у другого провайдера, на телефоне это особенно заметно.
- **Xray 26.10+** запрещает на клиенте VLESS без TLS на внешний адрес. Используй REALITY или TLS.
- **Chrome** с обычным профилем может обойти прокси через QUIC и WebRTC. Политика `ProxySettings` плюс проверка в отдельном профиле.
- **Claude Desktop на Windows** (MSIX) читает прокси только из политики `egressProxyUrl`. Переменные окружения не помогают.
- **Записи не гоняй через прокси.** `uploader.py` ходит напрямую, чтобы падение туннеля не останавливало доставку.
- **Рабочий VPN** (Check Point, Cisco и т. п.) и корпоративный браузер держи вне правил прокси и проверь совместимость сетевых фильтров до установки.

## 7. Что доделать после вырезания

- Windows: пересобрать и прогнать вручную. Тесты (`HubTests.cs`) были привязаны к прежней установке и удалены; напиши свои на `HubComponents.Audio`, `ProxyEngine.Observe`, `ConnectionMonitor.Classify`.
- `Set-ProxyGuard.ps1`: проверка Claude запускает его через `shell:AppsFolder\...`. Сверь AUMID на своей машине.
- `ChromeLauncher.cs`: `SecondaryExitIp` — заглушка, впиши IP второго выхода или убери отдельный порт Chrome.
- Mac: фильтр от утечек (Network Extension или LuLu) не включён, есть только наблюдение `network_audit.py`.
- Поле «статус распознавания» (`DoctorStatusPath`) необязательное: если сервер расшифровки пишет файл статуса, центр покажет его в строке записи.
