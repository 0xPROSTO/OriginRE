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

## Что перезапускать после обновления

Vector встраивает модуль в процесс только при запуске этого процесса.

- **SystemUI, лаунчер, Настройки, плагин SystemUI, SmartShot.** Достаточно перезапустить сам процесс, например `killall com.android.systemui` под root. После перезапуска SystemUI телефон блокируется.
- **Область `android` (`system_server`).** Это не отдельный процесс модуля, а ядро Android: он работает всегда и стартует вместе с системой, поэтому новые хуки в нём появляются только после его перезапуска. Полная перезагрузка для этого не нужна, хватает мягкого перезапуска Android поверх работающего ядра: `setprop ctl.restart zygote` под root. Root на уровне ядра (KernelSU и подобные) при этом сохраняется. Полная перезагрузка сбрасывает временный root.
- **Временный root на X300 (Vector подгружается после загрузки).** Восстановление root само перезапускает zygote и `system_server`, но код модуля в `system_server` не попадает (проверено 2026-11-09: прямой вызов `notifyScreenshotListeners` не оставляет записей модуля). Поэтому функции из `system_server` на таком root не работают ни после мягкого, ни после полного перезапуска: Pop Out по физическим кнопкам, восстановление предиктивного «назад». Уведомление о скриншоте поэтому перехватывается в SmartShot (`com.vivo.smartshot`, тоже в scope): ему хватает `am force-stop com.vivo.smartshot`.
