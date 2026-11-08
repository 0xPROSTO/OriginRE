# ZeroXWare

LSPosed/Vector-модуль для vivo X300 CN на OriginOS 7 (Android 17 / SDK 37). Автор — ZeroX (GitHub 0xPROSTO, Telegram @ProjectEVA02).

- Пакет приложения: `zrx.zeroxware.originRE`.
- Нужны root и Vector (LSPosed); scope модуля — в `app/src/main/resources/META-INF/xposed/scope.list`.
- Список модулей по разделам приложения: [docs/MODULES.md](docs/MODULES.md).
- Журнал проверок на устройстве: [docs/TEST_REPORT.md](docs/TEST_REPORT.md).

## Установка

1. Установи собранный APK.
2. Включи модуль ZeroXWare в Vector и отметь пакеты из scope.
3. Настрой модули в приложении ZeroXWare и перезапусти затронутые процессы (SystemUI, лаунчер).
