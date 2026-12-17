<p align="center"><img src="docs/brand/icon.png" width="128" alt="PanksVPN"></p>

# PanksVPN

Два Android-приложения из одной кодовой базы:

| Приложение | Для кого | Пакет |
| --- | --- | --- |
| **PanksVPN** | Пользователи: VLESS, VMess, Trojan, Shadowsocks и WDTT в одном списке серверов | `com.panksvpn.client` |
| **PanksVPN Admin** | Владелец серверов: установка и управление WDTT по SSH | `com.panksvpn.admin` |

## Клиент

- **Подписка без главного сервера.** Подписка хранит несколько равноправных адресов. Если один не отвечает, список берётся у следующего; если не отвечает ни один, сохранённые серверы остаются.
- **Переход на другой сервер**, когда текущий перестал пропускать трафик (протоколы Xray).
- **WDTT через VK** в трёх режимах: без аккаунта, со своим аккаунтом, анонимно по хешам. CAPTCHA всегда решает сам человек.
- Проверка серверов идёт TCP-подключением, без ICMP ping.
- Принимаются только подписки по HTTPS. Флаг `allowInsecure` в ссылках игнорируется.

### Несколько источников подписки

Вставьте все адреса сразу, каждый с новой строки. Либо пусть каждый сервер сам сообщает об остальных одним из способов:

```
#panks-mirrors: https://s2.example.com/sub/ID, https://s3.example.com/sub/ID     (строка в теле подписки)
X-Panks-Mirrors: https://s2.example.com/sub/ID                                  (HTTP-заголовок)
```

Ссылка для добавления в один тап: `panksvpn://add?url=https%3A%2F%2Fs1.example.com%2Fsub%2FID`

## Сборка

APK собирает GitHub Actions (`.github/workflows/android.yml`): тесты, сборка, затем запуск в эмуляторе с настоящим VLESS-сервером. Локально нужны JDK 17, Android SDK 36, NDK и Go 1.27:

```bash
scripts/build-xray.sh
./gradlew :app:assembleClientRelease :app:assembleAdminRelease
```

Для постоянной подписи добавьте секреты репозитория `KEYSTORE_BASE64` и `KEYSTORE_PASSWORD` (псевдоним ключа — `panksvpn`).

## Что ещё не сделано

WDTT в панели 3x-ui, управление 3x-ui и мониторинг в админском приложении, автоустановщик, группы пользователей, выдача доступа отдельного VK-аккаунта с сервера.

## Происхождение и лицензия

GPL-3.0, см. [LICENSE](LICENSE). Основано на [WDTT-Plus / TARVIS](https://github.com/Ivan4537/WDTT-Plus) v22 (Ivan4537), который развивает [proxy-turn-vk-android](https://github.com/amurcanov/proxy-turn-vk-android); исходное описание — в [UPSTREAM-README.md](UPSTREAM-README.md). Используются [Xray-core](https://github.com/XTLS/Xray-core) (MPL-2.0) и [AndroidLibXrayLite](https://github.com/2dust/AndroidLibXrayLite) (LGPL-3.0). Код приложения Happ не используется: он закрыт.
